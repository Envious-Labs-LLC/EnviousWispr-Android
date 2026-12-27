#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <numeric>
#include <mutex>
#include <sstream>
#include <string>
#include <unistd.h>
#include <utility>
#include <vector>

#include "chat.h"
#include "common.h"
#include "ggml-backend.h"
#include "jni_utf8.hpp"
#include "llama.h"
#include "sampling.h"

namespace {

constexpr const char * LOG_TAG = "S1Native";
constexpr int BATCH_SIZE = 512;
// Exact Android ARM64 CPU variant modules built by third_party/llama.cpp/ggml/src/CMakeLists.txt:532-538.
// The app APK also carries GenieX's libggml-cpu.so, libggml-opencl.so and libggml-hexagon.so, which are
// compiled for newer processors, so the loader below never probes anything outside this explicit list (#449).
// Probed via bare soname first (works under both useLegacyPackaging=false APK mapping and true extraction),
// falling back to nativeLibraryDir + "/" + name.
constexpr const char * CPU_VARIANT_NAMES[] = {
    "libggml-cpu-android_armv8.0_1.so",
    "libggml-cpu-android_armv8.2_1.so",
    "libggml-cpu-android_armv8.2_2.so",
    "libggml-cpu-android_armv8.6_1.so",
    "libggml-cpu-android_armv9.0_1.so",
    "libggml-cpu-android_armv9.2_1.so",
    "libggml-cpu-android_armv9.2_2.so",
};

// How the last generation ended (#449), read by S1Native.lastEnd. Codes match S1PortableRuntime; END_NONE means
// the call failed before it could end (an ERROR: string), never a timeout.
constexpr int END_NONE = -1;
constexpr int END_EOS = 0;
constexpr int END_LENGTH = 1;
constexpr int END_ABORTED = 2;
constexpr size_t MAX_PREFIX_STATE_BYTES = 64u * 1024u * 1024u;

std::mutex g_mutex;
bool g_backend_initialized = false;
std::string g_cpu_variant;
int g_context_size = 2048;
llama_model * g_model = nullptr;
llama_context * g_context = nullptr;
llama_batch g_batch{};
common_chat_templates_ptr g_templates;
llama_tokens g_cached_prefix_tokens;
std::vector<uint8_t> g_cached_prefix_state;
// Set by S1Native.abort from the deadline thread WITHOUT g_mutex (generation holds it); cleared by resetAbort
// before the deadline is armed. Checked between steps and, through the llama abort callback, inside a decode.
std::atomic<bool> g_abort{false};
// The later-use adapter loaded ahead by dictionaryWarmAdapter (#574 B1); owned by g_model, forgotten by free_model.
llama_adapter_lora * g_use_adapter = nullptr;
std::string g_use_adapter_path;
#ifdef EW_DICTIONARY_BENCH
// Lab bench only (#574 Phase A, -PdictionaryQualification=true debug libraries): one adapter for many rows.
// Owned by g_model; free_model forgets it.
llama_adapter_lora * g_bench_adapter = nullptr;
std::string g_bench_adapter_path;
// Last shipped later-use call: adapter init ms, prefix restore ms, decode ms, restored prefix tokens.
double g_last_use_stages[4] = {0, 0, 0, 0};
#endif
int g_last_end[4] = {END_NONE, 0, 0, 0};

void log_info(const std::string & message) {
    __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "%s", message.c_str());
}

// llama.cpp's log text is vendor text this app does not control (model paths and tensor names today,
// whatever a later version adds); none of it reaches logcat (#194, the same silence the GenieX runtime keeps). A failed load still reports
// through the fixed JNI error strings below and a healthy one through log_info's summary line.
void llama_log_callback(ggml_log_level, const char *, void *) {
}

bool abort_requested(void *) {
    return g_abort.load(std::memory_order_relaxed);
}

// Picks the best CPU variant this processor can run by each module's own ggml_backend_score (which reads the
// processor's feature report), then registers only that one. Never ggml_backend_load_all_from_path: with no
// variant of a name it falls back to a base libggml-<name>.so, which in this APK is GenieX's (#449).
bool load_cpu_backend(const std::string & directory) {
    int best_score = 0;
    std::string best_spec;
    std::string best_name;
    for (const char * name : CPU_VARIANT_NAMES) {
        std::string spec = name;
        void * handle = dlopen(spec.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (handle == nullptr && !directory.empty()) {
            spec = directory + "/" + name;
            handle = dlopen(spec.c_str(), RTLD_NOW | RTLD_LOCAL);
        }
        if (handle == nullptr) continue;
        auto score = reinterpret_cast<int (*)()>(dlsym(handle, "ggml_backend_score"));
        const int value = score == nullptr ? 0 : score();
        if (value > best_score) {
            best_score = value;
            best_spec = spec;
            best_name = name;
        }
        dlclose(handle);
    }
    if (best_score == 0 || ggml_backend_load(best_spec.c_str()) == nullptr) return false;
    g_cpu_variant = best_name;
    return true;
}

std::string from_jstring(JNIEnv * env, jstring value) {
    return ew::jni::fromJava(env, value);
}

jstring to_jstring(JNIEnv * env, const std::string & value) {
    return ew::jni::toJava(env, value);
}

void clear_prefix_cache() {
    llama_tokens().swap(g_cached_prefix_tokens);
    std::vector<uint8_t>().swap(g_cached_prefix_state);
}

struct SamplerGuard {
    common_sampler * sampler = nullptr;
    ~SamplerGuard() {
        if (sampler != nullptr) {
            common_sampler_free(sampler);
        }
    }
};

void free_model() {
    clear_prefix_cache();
    g_use_adapter = nullptr;
    g_use_adapter_path.clear();
#ifdef EW_DICTIONARY_BENCH
    g_bench_adapter = nullptr;
    g_bench_adapter_path.clear();
#endif
    g_templates.reset();
    if (g_batch.token != nullptr) {
        llama_batch_free(g_batch);
        g_batch = {};
    }
    if (g_context != nullptr) {
        llama_free(g_context);
        g_context = nullptr;
    }
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
}

// 0 decoded, 1 failed, 2 aborted.
int decode_tokens(const llama_tokens & tokens, size_t start_index = 0) {
    int position = static_cast<int>(start_index);
    for (size_t offset = start_index; offset < tokens.size(); offset += BATCH_SIZE) {
        if (g_abort.load()) return 2;
        const size_t count = std::min(static_cast<size_t>(BATCH_SIZE), tokens.size() - offset);
        common_batch_clear(g_batch);
        for (size_t index = 0; index < count; ++index) {
            const bool needs_logits = (offset + index) == tokens.size() - 1;
            common_batch_add(g_batch, tokens[offset + index], position++, {0}, needs_logits);
        }
        const int result = llama_decode(g_context, g_batch);
        if (g_abort.load()) return 2;
        if (result != 0) return 1;
    }
    return 0;
}

bool warm_prefix_state(const std::string & system_prompt) {
    clear_prefix_cache();
    if (g_model == nullptr || g_context == nullptr || !g_templates || system_prompt.empty()) {
        return false;
    }
    if (g_abort.load()) return false;

    try {
        common_chat_templates_inputs inputs;
        inputs.messages = {
            {"system", system_prompt},
        };
        inputs.add_generation_prompt = false;
        inputs.use_jinja = true;
        inputs.enable_thinking = false;

        const std::string prompt = common_chat_templates_apply(g_templates.get(), inputs).prompt;
        llama_tokens prefix_tokens = common_tokenize(g_context, prompt, true, true);
        if (prefix_tokens.empty() || static_cast<int>(prefix_tokens.size()) >= g_context_size - 16) {
            return false;
        }

        llama_memory_clear(llama_get_memory(g_context), true);
        const int decoded = decode_tokens(prefix_tokens);
        if (decoded != 0) {
            llama_memory_clear(llama_get_memory(g_context), true);
            return false;
        }

        const size_t state_size = llama_state_seq_get_size(g_context, 0);
        if (state_size == 0 || state_size > MAX_PREFIX_STATE_BYTES) {
            llama_memory_clear(llama_get_memory(g_context), true);
            return false;
        }

        std::vector<uint8_t> state(state_size);
        const size_t written = llama_state_seq_get_data(g_context, state.data(), state.size(), 0);
        if (written != state_size) {
            llama_memory_clear(llama_get_memory(g_context), true);
            return false;
        }
        // Move only after capture succeeds so an allocation failure earlier cannot leave a partial snapshot.
        g_cached_prefix_tokens = std::move(prefix_tokens);
        g_cached_prefix_state = std::move(state);
        return true;
    } catch (...) {
        clear_prefix_cache();
        if (g_context != nullptr) {
            llama_memory_clear(llama_get_memory(g_context), true);
        }
        return false;
    }
}

std::string aborted(int prompt_tokens, int generated) {
    g_last_end[0] = END_ABORTED;
    g_last_end[1] = generated;
    g_last_end[2] = prompt_tokens;
    g_last_end[3] = 0;
    return "ERROR: S1 generation aborted";
}

// Copy-ahead (prompt-lookup) decoding (#510). Polish mostly copies the transcript, so after each token the next few
// are guessed from where the recent output last appeared in prompt+output, decoded in ONE batch with logits for
// each, and checked one by one by the same greedy sampler. The matching prefix is kept, the first mismatch is the
// sampler's own token, and the rejected positions are removed from the cache. Greedy output is the one-token loop's
// output, except where batched arithmetic flips a near-tie (the fidelity check in #510 measures that).
constexpr int COPY_AHEAD_GUESSES = 4;
// Stats of the last generation, counts only: [decode calls, guessed tokens, accepted guesses, recoveries].
int g_copy_ahead_stats[4] = {0, 0, 0, 0};

#ifdef EW_COPY_AHEAD_TEST_SWITCHES
// Debug builds only (llama-android/build.gradle.kts): device tests drive every branch through these. A release
// library is compiled without them, so nothing outside a test can change decoding.
int test_switch(const char * name, int fallback) {
    const char * value = getenv(name);
    return value == nullptr ? fallback : atoi(value);
}
// EW_COPY_AHEAD_GUESSES=<n>: guesses per step (0 runs the one-token loop, the removal control).
int copy_ahead_guesses() { return std::clamp(test_switch("EW_COPY_AHEAD_GUESSES", COPY_AHEAD_GUESSES), 0, 16); }
// EW_COPY_AHEAD_FAULT=1 fails the first guess batch's decode; =2 makes the first cache removal report failure.
int copy_ahead_fault() { return test_switch("EW_COPY_AHEAD_FAULT", 0); }
// EW_COPY_AHEAD_ACCEPT_ALL=1 accepts every guess unchecked: the mutation the fidelity oracle must catch.
bool copy_ahead_accept_all() { return test_switch("EW_COPY_AHEAD_ACCEPT_ALL", 0) == 1; }
#else
int copy_ahead_guesses() { return COPY_AHEAD_GUESSES; }
int copy_ahead_fault() { return 0; }
bool copy_ahead_accept_all() { return false; }
#endif

// Guesses this loaded model may verify. Transformers only, classified by the model's own properties, never a model
// list. On a recurrent or hybrid model (EG-1 Micro, qwen35) copy-ahead lost dictated words on lab phones (#510,
// 2026-11-14, LONG-01 on Galaxy A26 and Pixel 7: after a comma flip, "one backend engineer" became "one"); the cause
// was not isolated (batched arithmetic or recurrent rollback). Reopen only with a fidelity run showing no word
// change on that model.
int copy_ahead_limit() {
    if (llama_model_is_recurrent(g_model) || llama_model_is_hybrid(g_model)) return 0;
    return copy_ahead_guesses();
}

// Longest recent n-gram (3, then 2, then 1 token) found earlier in history; `guess` gets the tokens that followed it.
void lookup_guess(const llama_tokens & history, int max_guess, llama_tokens & guess) {
    guess.clear();
    if (max_guess <= 0) return;
    const int size = static_cast<int>(history.size());
    for (int n = 3; n >= 1 && guess.empty(); --n) {
        if (size <= n) continue;
        for (int start = size - n - 1; start >= 0; --start) {
            if (!std::equal(history.end() - n, history.end(), history.begin() + start)) continue;
            for (int i = start + n; i < size - n && static_cast<int>(guess.size()) < max_guess; ++i) {
                guess.push_back(history[i]);
            }
            if (!guess.empty()) break;
        }
    }
}

// Rebuilds the cache from the committed tokens alone after a speculative failure: a refused removal leaves rejected
// positions in place and a failed decode leaves the cache undefined, so neither can be patched in place.
// Restores the seq-0 prefix when it still matches, else decodes from the start. The sampler is not touched, so
// nothing is accepted twice; the last committed token's logits are valid afterwards. 0 rebuilt, 1 failed, 2 aborted.
int rebuild_committed(const llama_tokens & committed) {
    llama_memory_clear(llama_get_memory(g_context), true);
    if (!g_cached_prefix_tokens.empty() && !g_cached_prefix_state.empty() &&
        committed.size() > g_cached_prefix_tokens.size() &&
        std::equal(g_cached_prefix_tokens.begin(), g_cached_prefix_tokens.end(), committed.begin())) {
        const size_t restored = llama_state_seq_set_data(
            g_context, g_cached_prefix_state.data(), g_cached_prefix_state.size(), 0);
        if (restored == g_cached_prefix_state.size()) return decode_tokens(committed, g_cached_prefix_tokens.size());
        llama_memory_clear(llama_get_memory(g_context), true);
    }
    return decode_tokens(committed);
}

// The generation loop with copy-ahead. `position` is the next cache position after the prompt. Returns END_EOS,
// END_LENGTH, END_ABORTED, or END_NONE for a decode failure the one-token loop would also have reported. After a
// recoverable speculative failure it rebuilds the cache and continues with guessing off, under the same token
// allowance and the caller's same deadline.
int generate_copy_ahead(common_sampler * sampler, const llama_vocab * vocab, const llama_tokens & prompt_tokens,
                        int max_tokens, int limit, int position, std::string & output, int & generated) {
    llama_tokens committed = prompt_tokens;  // prompt plus every emitted token, in cache order
    llama_tokens guess;
    llama_memory_t memory = llama_get_memory(g_context);
    int fault = copy_ahead_fault();
    const bool accept_all = copy_ahead_accept_all();
    // `next` is sampled and accepted by the sampler but not yet emitted.
    llama_token next = common_sampler_sample(sampler, g_context, -1);
    common_sampler_accept(sampler, next, true);
    while (true) {
        if (g_abort.load()) return END_ABORTED;
        if (llama_vocab_is_eog(vocab, next)) return END_EOS;
        output += common_token_to_piece(g_context, next);
        committed.push_back(next);
        if (++generated >= max_tokens) return END_LENGTH;

        const int room = std::min({limit, max_tokens - generated, g_context_size - position - 2, BATCH_SIZE - 1});
        lookup_guess(committed, room, guess);

        const int base = position;
        common_batch_clear(g_batch);
        common_batch_add(g_batch, next, base, {0}, true);
        for (size_t i = 0; i < guess.size(); ++i) {
            common_batch_add(g_batch, guess[i], base + 1 + static_cast<int>(i), {0}, true);
        }
        int result = llama_decode(g_context, g_batch);
        if (fault == 1 && !guess.empty()) { result = -1; fault = 0; }
        if (g_abort.load()) return END_ABORTED;
        if (result != 0) {
            if (guess.empty()) return END_NONE;  // the one-token step failed: exactly today's error
            limit = 0;
            g_copy_ahead_stats[3] += 1;
            const int rebuilt = rebuild_committed(committed);
            if (rebuilt == 2) return END_ABORTED;
            if (rebuilt != 0) return END_NONE;
            position = static_cast<int>(committed.size());
            next = common_sampler_sample(sampler, g_context, -1);
            common_sampler_accept(sampler, next, true);
            continue;
        }
        g_copy_ahead_stats[0] += 1;
        g_copy_ahead_stats[1] += static_cast<int>(guess.size());

        size_t accepted = 0;
        while (true) {
            if (g_abort.load()) return END_ABORTED;
            llama_token token = common_sampler_sample(sampler, g_context, static_cast<int>(accepted));
            if (g_abort.load()) return END_ABORTED;
            if (accept_all && accepted < guess.size()) token = guess[accepted];
            common_sampler_accept(sampler, token, true);
            if (accepted < guess.size() && token == guess[accepted] && !llama_vocab_is_eog(vocab, token)) {
                output += common_token_to_piece(g_context, token);
                committed.push_back(token);
                ++accepted;
                g_copy_ahead_stats[2] += 1;
                if (++generated >= max_tokens) return END_LENGTH;
                continue;
            }
            next = token;
            break;
        }
        position = base + 1 + static_cast<int>(accepted);
        if (accepted == guess.size()) continue;
        if (llama_vocab_is_eog(vocab, next)) return END_EOS;  // nothing more is decoded, so no removal is needed
        bool removed = llama_memory_seq_rm(memory, 0, position, -1);
        if (fault == 2) { removed = false; fault = 0; }
        if (!removed) {
            // `next` stays pending (accepted, not emitted): the rebuilt cache ends at the last committed token.
            limit = 0;
            g_copy_ahead_stats[3] += 1;
            const int rebuilt = rebuild_committed(committed);
            if (rebuilt == 2) return END_ABORTED;
            if (rebuilt != 0) return END_NONE;
            position = static_cast<int>(committed.size());
        }
    }
}

// Stands in for the user's text while the chat template renders, so the template's own text and the
// dictation can be tokenized apart. Plain ASCII the fixed template never contains.
constexpr const char * USER_TEXT_PLACEHOLDER = "S1USERTEXTPLACEHOLDER7F3C9A";

// The dictation may spell a control token (`<|im_end|>`, `</think>`). Tokenized with special parsing it would
// become the real token and let dictated text close the user turn, so only the template's text around it parses
// specials. Empty when the placeholder is not in the rendered template exactly once.
llama_tokens tokenize_with_plain_user_text(const std::string & rendered, const std::string & user_prompt) {
    const std::string placeholder(USER_TEXT_PLACEHOLDER);
    const size_t at = rendered.find(placeholder);
    if (at == std::string::npos || rendered.find(placeholder, at + placeholder.size()) != std::string::npos) return {};
    const std::string head_text = rendered.substr(0, at);
    const std::string tail_text = rendered.substr(at + placeholder.size());
    llama_tokens tokens = common_tokenize(g_context, head_text, true, true);
    if (!head_text.empty() && tokens.empty()) return {};
    const llama_tokens body = common_tokenize(g_context, user_prompt, false, false);
    if (!user_prompt.empty() && body.empty()) return {};
    const llama_tokens tail = common_tokenize(g_context, tail_text, false, true);
    if (!tail_text.empty() && tail.empty()) return {};
    tokens.insert(tokens.end(), body.begin(), body.end());
    tokens.insert(tokens.end(), tail.begin(), tail.end());
    return tokens;
}

std::string generate_text(const std::string & system_prompt,
                          const std::string & user_prompt,
                          int requested_tokens) {
    g_last_end[0] = END_NONE; g_last_end[1] = 0; g_last_end[2] = 0; g_last_end[3] = 0;
    if (g_model == nullptr || g_context == nullptr || !g_templates) {
        return "ERROR: S1-mini is not loaded";
    }
    if (g_abort.load()) return aborted(0, 0);

    common_chat_templates_inputs inputs;
    inputs.messages = {
        {"system", system_prompt},
        {"user", USER_TEXT_PLACEHOLDER},
    };
    inputs.add_generation_prompt = true;
    inputs.use_jinja = true;
    inputs.enable_thinking = false;

    std::string prompt;
    try {
        prompt = common_chat_templates_apply(g_templates.get(), inputs).prompt;
    } catch (const std::exception &) {
        // Never the exception's text: a template error can quote the prompt (#449).
        return "ERROR: Chat template failed";
    }

    try {
        llama_tokens prompt_tokens = tokenize_with_plain_user_text(prompt, user_prompt);
        if (prompt_tokens.empty()) {
            // A template that rewrote the placeholder: the whole prompt as before. The app's prompt builders
            // already break control tokens in the dictation (PolishInputOutputGuard).
            inputs.messages[1].content = user_prompt;
            try {
                prompt = common_chat_templates_apply(g_templates.get(), inputs).prompt;
            } catch (const std::exception &) {
                return "ERROR: Chat template failed";
            }
            prompt_tokens = common_tokenize(g_context, prompt, true, true);
        }
        if (prompt_tokens.empty()) return "ERROR: S1 prompt tokenization failed";
        const int prompt_count = static_cast<int>(prompt_tokens.size());

        const int available_tokens = g_context_size - prompt_count - 8;
        if (available_tokens <= 0) return "ERROR: S1 prompt exceeds the mobile context limit";
        const int max_tokens = std::max(1, std::min(requested_tokens, available_tokens));

        bool used_prefix_cache = false;
        if (!g_cached_prefix_tokens.empty() &&
            !g_cached_prefix_state.empty() &&
            prompt_tokens.size() > g_cached_prefix_tokens.size() &&
            std::equal(g_cached_prefix_tokens.begin(), g_cached_prefix_tokens.end(), prompt_tokens.begin())) {
            try {
                llama_memory_clear(llama_get_memory(g_context), true);
                const size_t restored = llama_state_seq_set_data(
                    g_context, g_cached_prefix_state.data(), g_cached_prefix_state.size(), 0);
                if (restored == g_cached_prefix_state.size()) {
                    const int suffix_decoded = decode_tokens(prompt_tokens, g_cached_prefix_tokens.size());
                    if (suffix_decoded == 2) return aborted(prompt_count, 0);
                    if (suffix_decoded == 0) {
                        used_prefix_cache = true;
                    } else {
                        clear_prefix_cache();
                        llama_memory_clear(llama_get_memory(g_context), true);
                    }
                } else {
                    clear_prefix_cache();
                    llama_memory_clear(llama_get_memory(g_context), true);
                }
            } catch (...) {
                clear_prefix_cache();
                llama_memory_clear(llama_get_memory(g_context), true);
                used_prefix_cache = false;
            }
        }
        if (!used_prefix_cache) {
            llama_memory_clear(llama_get_memory(g_context), true);
            const int decoded = decode_tokens(prompt_tokens);
            if (decoded == 2) return aborted(prompt_count, 0);
            if (decoded != 0) return "ERROR: Prompt decode failed";
        }

        common_params_sampling sampling;
        sampling.temp = 0.0f;
        sampling.top_k = 0;
        sampling.top_p = 1.0f;
        sampling.min_p = 0.0f;
        sampling.penalty_repeat = 1.0f;
        SamplerGuard sampler{common_sampler_init(g_model, sampling)};
        if (sampler.sampler == nullptr) return "ERROR: S1 sampler initialization failed";

        std::string output;
        int position = prompt_count;
        const llama_vocab * vocab = llama_model_get_vocab(g_model);
        int end = END_LENGTH;
        int generated = 0;

        std::fill(std::begin(g_copy_ahead_stats), std::end(g_copy_ahead_stats), 0);
        if (const int limit = copy_ahead_limit(); limit > 0) {
            const int copy_end = generate_copy_ahead(
                sampler.sampler, vocab, prompt_tokens, max_tokens, limit, position, output, generated);
            std::ostringstream stats;
            stats << "copy-ahead decodes " << g_copy_ahead_stats[0] << " | guessed " << g_copy_ahead_stats[1]
                  << " | accepted " << g_copy_ahead_stats[2] << " | recoveries " << g_copy_ahead_stats[3];
            log_info(stats.str());
            // A deadline that fired during the final acceptance or the log line still wins over a normal end.
            if (g_abort.load() || copy_end == END_ABORTED) return aborted(prompt_count, generated);
            if (copy_end == END_NONE) return "ERROR: S1 generation decode failed";
            g_last_end[0] = copy_end;
            g_last_end[1] = copy_end == END_EOS ? generated : max_tokens;
            g_last_end[2] = prompt_count;
            g_last_end[3] = used_prefix_cache ? 1 : 0;
            return output;
        }

        for (; generated < max_tokens; ++generated) {
            if (g_abort.load()) {
                return aborted(prompt_count, generated);
            }
            const llama_token token = common_sampler_sample(sampler.sampler, g_context, -1);
            common_sampler_accept(sampler.sampler, token, true);
            if (llama_vocab_is_eog(vocab, token)) {
                end = END_EOS;
                break;
            }

            output += common_token_to_piece(g_context, token);

            common_batch_clear(g_batch);
            common_batch_add(g_batch, token, position++, {0}, true);
            const int result = llama_decode(g_context, g_batch);
            if (g_abort.load()) {
                return aborted(prompt_count, generated + 1);
            }
            if (result != 0) {
                return "ERROR: S1 generation decode failed";
            }
        }

        g_last_end[0] = end;
        g_last_end[1] = end == END_EOS ? generated : max_tokens;
        g_last_end[2] = prompt_count;
        g_last_end[3] = used_prefix_cache ? 1 : 0;
        return output;
    } catch (...) {
        clear_prefix_cache();
        if (g_context != nullptr) {
            llama_memory_clear(llama_get_memory(g_context), true);
        }
        return "ERROR: Out of memory during local polish";
    }
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_envi_wispr_llama_S1Native_initialize(
    JNIEnv * env, jobject, jstring native_library_dir) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_backend_initialized) {
        llama_log_set(llama_log_callback, nullptr);
        if (!load_cpu_backend(from_jstring(env, native_library_dir))) {
            return to_jstring(env, "ERROR: No CPU backend could load");
        }
        llama_backend_init();
        g_backend_initialized = true;
    }
    return to_jstring(env, g_cpu_variant + " | " + llama_print_system_info());
}

static jstring load_model(
    JNIEnv * env, jstring model_path, jint context_size, jint thread_count, bool single_decision) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_backend_initialized) return to_jstring(env, "ERROR: Runtime is not initialized");

    free_model();
    g_context_size = std::clamp(static_cast<int>(context_size), 512, 4096);
    // The checker decodes once after preparation and remains subject to its own deadline.
    // Ordinary polish keeps the two-core reserve used for its longer multi-token runs.
    const int reserved_cores = single_decision ? 0 : 2;
    const int available_threads = std::max(2L, sysconf(_SC_NPROCESSORS_ONLN) - reserved_cores);
    const int threads = std::clamp(static_cast<int>(thread_count), 2, available_threads);

    llama_model_params model_params = llama_model_default_params();
    model_params.use_extra_bufts = !single_decision;
    const std::string path = from_jstring(env, model_path);
    g_model = llama_model_load_from_file(path.c_str(), model_params);
    if (g_model == nullptr) return to_jstring(env, "ERROR: Unable to load S1-mini model");

    llama_context_params context_params = llama_context_default_params();
    context_params.n_ctx = g_context_size;
    context_params.n_batch = BATCH_SIZE;
    context_params.n_ubatch = BATCH_SIZE;
    context_params.n_threads = threads;
    context_params.n_threads_batch = threads;
    context_params.abort_callback = abort_requested;
    context_params.abort_callback_data = nullptr;
    g_context = llama_init_from_model(g_model, context_params);
    if (g_context == nullptr) {
        free_model();
        return to_jstring(env, "ERROR: Unable to allocate S1-mini context");
    }

    g_batch = llama_batch_init(BATCH_SIZE, 0, 1);
    if (!single_decision) {
        g_templates = common_chat_templates_init(g_model, "");
        if (!g_templates) {
            free_model();
            return to_jstring(env, "ERROR: S1-mini chat template is unavailable");
        }
    }

    char description[256];
    llama_model_desc(g_model, description, sizeof(description));
    std::ostringstream status;
    status << description << " | context " << g_context_size << " | threads " << threads
           << " | copy-ahead " << copy_ahead_limit();
    log_info(status.str());
    return to_jstring(env, status.str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_envi_wispr_llama_S1Native_loadModel(
    JNIEnv * env, jobject, jstring model_path, jint context_size, jint thread_count) {
    return load_model(env, model_path, context_size, thread_count, false);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_envi_wispr_llama_S1Native_loadDictionaryBase(JNIEnv * env, jobject, jstring model_path) {
    // One short decision cannot amortize repacking the shared model weights.
    return load_model(env, model_path, 512, 4, true);
}

// Scoring core shared by the shipped later-use check and the lab bench (#574 Phase A), so the bench measures the
// shipped scorer. Caller holds g_mutex and has a loaded base. status: 0 scored, 1 valid abstention (neither letter
// in the top 20), 2 failed. top_b: the shipped P(B) = b / (a + b) over exact one-byte "A"/"B" pieces in the top 20.
// full_*: the same pieces over the whole vocabulary (full-logit candidate; reported, never used by the shipped path).
struct DictionaryScore {
    int status = 2;
    double top_b = -1.0;
    double full_b = -1.0;
    double full_mass_a = 0.0;
    double full_mass_b = 0.0;
    int tokens = 0;
    int cached = 0;
    double restore_ms = 0;
    double decode_ms = 0;
};

DictionaryScore dictionary_score_with_adapter(llama_adapter_lora * adapter, const llama_tokens & tokens,
                                              const std::string * prefix_path, bool full_vocabulary = false) {
    DictionaryScore out;
    if (g_model == nullptr || g_context == nullptr || adapter == nullptr) return out;
    out.tokens = static_cast<int>(tokens.size());
    if (tokens.empty() || tokens.size() > BATCH_SIZE) return out;
    float scale = 1.0f;
    if (llama_set_adapters_lora(g_context, &adapter, 1, &scale) != 0) return out;
    const auto memory = llama_get_memory(g_context);
    llama_memory_clear(memory, false);

    size_t cached = 0;
#ifdef EW_DICTIONARY_BENCH
    const auto restore_begin = ggml_time_us();
#endif
    if (prefix_path != nullptr) {
        llama_tokens prefix(tokens.size());
        const size_t restored = llama_state_seq_load_file(g_context, prefix_path->c_str(), 0,
            prefix.data(), prefix.size(), &cached);
        if (restored == 0 || cached == 0 || cached >= tokens.size() ||
            !std::equal(prefix.begin(), prefix.begin() + cached, tokens.begin()) ||
            llama_memory_seq_pos_max(memory, 0) != static_cast<llama_pos>(cached) - 1) {
            llama_memory_clear(memory, false);
            cached = 0;
        }
    }
    out.cached = static_cast<int>(cached);
#ifdef EW_DICTIONARY_BENCH
    const auto decode_begin = ggml_time_us();
    out.restore_ms = (decode_begin - restore_begin) / 1000.0;
#endif
    if (decode_tokens(tokens, cached) != 0) return out;
#ifdef EW_DICTIONARY_BENCH
    out.decode_ms = (ggml_time_us() - decode_begin) / 1000.0;
#endif
    const float * logits = llama_get_logits_ith(g_context, -1);
    const auto * vocab = llama_model_get_vocab(g_model);
    const int count = llama_vocab_n_tokens(vocab);
    constexpr int top_count = 20;
    if (logits == nullptr || count < top_count) return out;
    std::vector<llama_token> ranked(count);
    std::iota(ranked.begin(), ranked.end(), 0);
    std::partial_sort(ranked.begin(), ranked.begin() + top_count, ranked.end(),
        [logits](llama_token a, llama_token b) {
            if (!std::isfinite(logits[a])) return false;
            if (!std::isfinite(logits[b])) return true;
            return logits[a] == logits[b] ? a < b : logits[a] > logits[b];
        });
    double a = 0;
    double b = 0;
    for (int i = 0; i < top_count && std::isfinite(logits[ranked[i]]); ++i) {
        char piece[4];
        if (llama_token_to_piece(vocab, ranked[i], piece, sizeof(piece), 0, false) != 1) continue;
        const auto weight = std::exp(static_cast<double>(logits[ranked[i]]) - logits[ranked[0]]);
        if (piece[0] == 'A') a += weight;
        if (piece[0] == 'B') b += weight;
    }
    out.top_b = a + b > 0 ? b / (a + b) : -1.0;
    out.status = a + b > 0 ? 0 : 1;
    (void) full_vocabulary;
#ifdef EW_DICTIONARY_BENCH
    // Full-vocabulary masses, normalised by the whole softmax (max-shifted). Bench accuracy entry only, so the shipped
    // one-shot call times the same work in lab and release libraries.
    if (!full_vocabulary) return out;
    const double top = logits[ranked[0]];
    double total = 0;
    double full_a = 0;
    double full_b = 0;
    for (llama_token t = 0; t < count; ++t) {
        if (!std::isfinite(logits[t])) continue;
        const double w = std::exp(static_cast<double>(logits[t]) - top);
        total += w;
        char piece[4];
        if (llama_token_to_piece(vocab, t, piece, sizeof(piece), 0, false) != 1) continue;
        if (piece[0] == 'A') full_a += w;
        if (piece[0] == 'B') full_b += w;
    }
    if (total > 0) {
        out.full_mass_a = full_a / total;
        out.full_mass_b = full_b / total;
        out.full_b = full_a + full_b > 0 ? full_b / (full_a + full_b) : -1.0;
    }
#endif
    return out;
}

// Runs once on a fresh S1 context in the dictionary worker. Unload frees the adapter with the model.
extern "C" JNIEXPORT jdouble JNICALL
Java_com_envi_wispr_llama_S1Native_dictionaryUseScore(
    JNIEnv * env, jobject, jstring adapter_path, jstring prompt, jstring prefix_path) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_model == nullptr || g_context == nullptr) return -1.0;
    const auto tokens = common_tokenize(g_context, from_jstring(env, prompt), true, true);
    if (tokens.empty() || tokens.size() > BATCH_SIZE) return -1.0;
    const auto path = from_jstring(env, adapter_path);
#ifdef EW_DICTIONARY_BENCH
    const auto adapter_begin = ggml_time_us();
#endif
    auto * adapter = g_use_adapter != nullptr && g_use_adapter_path == path ? g_use_adapter
        : llama_adapter_lora_init(g_model, path.c_str());
    if (adapter == nullptr) return -1.0;
#ifdef EW_DICTIONARY_BENCH
    const double adapter_ms = (ggml_time_us() - adapter_begin) / 1000.0;
#endif
    std::string saved_path;
    if (prefix_path != nullptr) saved_path = from_jstring(env, prefix_path);
    const auto score = dictionary_score_with_adapter(adapter, tokens, prefix_path != nullptr ? &saved_path : nullptr);
#ifdef EW_DICTIONARY_BENCH
    g_last_use_stages[0] = adapter_ms;
    g_last_use_stages[1] = score.restore_ms;
    g_last_use_stages[2] = score.decode_ms;
    g_last_use_stages[3] = score.cached;
#endif
    return score.status == 0 ? score.top_b : -1.0;
}

#ifdef EW_DICTIONARY_BENCH
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_envi_wispr_llama_S1Native_dictionaryLastUseStages(JNIEnv * env, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    jdoubleArray result = env->NewDoubleArray(4);
    if (result != nullptr) env->SetDoubleArrayRegion(result, 0, 4, g_last_use_stages);
    return result;
}

// Returns [status, top_b, full_b, full_mass_a, full_mass_b, tokens, cached, decode_ms]; status 2 on failure.
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_envi_wispr_llama_S1Native_dictionaryBenchScore(
    JNIEnv * env, jobject, jstring adapter_path, jstring prompt, jstring prefix_path) {
    std::lock_guard<std::mutex> lock(g_mutex);
    DictionaryScore score;
    double elapsed_ms = 0;
    if (g_model != nullptr && g_context != nullptr) {
        const auto path = from_jstring(env, adapter_path);
        if (g_bench_adapter == nullptr || g_bench_adapter_path != path) {
            g_bench_adapter = llama_adapter_lora_init(g_model, path.c_str());
            g_bench_adapter_path = g_bench_adapter != nullptr ? path : std::string();
        }
        std::string saved_path;
        if (prefix_path != nullptr) saved_path = from_jstring(env, prefix_path);
        const auto begin = ggml_time_us();
        const auto tokens = common_tokenize(g_context, from_jstring(env, prompt), true, true);
        if (!tokens.empty() && tokens.size() <= BATCH_SIZE) {
            score = dictionary_score_with_adapter(g_bench_adapter, tokens, prefix_path != nullptr ? &saved_path : nullptr, true);
        } else {
            score.tokens = static_cast<int>(tokens.size());
        }
        elapsed_ms = (ggml_time_us() - begin) / 1000.0;
    }
    const jdouble values[8] = {static_cast<double>(score.status), score.top_b, score.full_b, score.full_mass_a,
        score.full_mass_b, static_cast<double>(score.tokens), static_cast<double>(score.cached), elapsed_ms};
    jdoubleArray result = env->NewDoubleArray(8);
    if (result != nullptr) env->SetDoubleArrayRegion(result, 0, 8, values);
    return result;
}
#endif

// Loads the later-use adapter on the loaded base ahead of the check (#574 B1 warm-up). Freed with the model.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_envi_wispr_llama_S1Native_dictionaryWarmAdapter(JNIEnv * env, jobject, jstring adapter_path) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_model == nullptr) return JNI_FALSE;
    const auto path = from_jstring(env, adapter_path);
    if (g_use_adapter == nullptr || g_use_adapter_path != path) {
        g_use_adapter = llama_adapter_lora_init(g_model, path.c_str());
        g_use_adapter_path = g_use_adapter != nullptr ? path : std::string();
    }
    return g_use_adapter != nullptr ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_envi_wispr_llama_S1Native_warmPrefix(
    JNIEnv * env, jobject, jstring system_prompt) {
    std::lock_guard<std::mutex> lock(g_mutex);
    try {
        return warm_prefix_state(from_jstring(env, system_prompt)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        clear_prefix_cache();
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_envi_wispr_llama_S1Native_generate(
    JNIEnv * env, jobject, jstring system_prompt, jstring user_prompt, jint max_tokens) {
    std::lock_guard<std::mutex> lock(g_mutex);
    try {
        return to_jstring(env, generate_text(
            from_jstring(env, system_prompt),
            from_jstring(env, user_prompt),
            static_cast<int>(max_tokens)));
    } catch (...) {
        clear_prefix_cache();
        return to_jstring(env, "ERROR: Out of memory during local polish");
    }
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_envi_wispr_llama_S1Native_lastEnd(JNIEnv * env, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    jintArray result = env->NewIntArray(4);
    if (result != nullptr) env->SetIntArrayRegion(result, 0, 4, g_last_end);
    return result;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_envi_wispr_llama_S1Native_lastCopyAheadStats(JNIEnv * env, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    jintArray result = env->NewIntArray(4);
    if (result != nullptr) env->SetIntArrayRegion(result, 0, 4, g_copy_ahead_stats);
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_envi_wispr_llama_S1Native_resetAbort(JNIEnv *, jobject) {
    g_abort.store(false);
}

extern "C" JNIEXPORT void JNICALL
Java_com_envi_wispr_llama_S1Native_abort(JNIEnv *, jobject) {
    g_abort.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_envi_wispr_llama_S1Native_unload(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    free_model();
}

#ifdef EW_S1_TEST_SWITCHES
extern "C" JNIEXPORT jstring JNICALL
Java_com_envi_wispr_llama_S1Native_testTextRoundTrip(JNIEnv * env, jobject, jstring value) {
    return to_jstring(env, from_jstring(env, value));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_envi_wispr_llama_S1Native_testUtf8Hex(JNIEnv * env, jobject, jstring value) {
    return to_jstring(env, ew::jni::toUtf8Hex(from_jstring(env, value)));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_envi_wispr_llama_S1Native_testInvalidUtf8ToJava(JNIEnv * env, jobject, jbyteArray bytes) {
    if (bytes == nullptr) return to_jstring(env, "");
    const jsize len = env->GetArrayLength(bytes);
    std::string raw(static_cast<size_t>(len), '\0');
    if (len > 0) {
        env->GetByteArrayRegion(bytes, 0, len, reinterpret_cast<jbyte *>(raw.data()));
    }
    return to_jstring(env, raw);
}
#endif
