use jni::objects::{JCharArray, JObject};
use jni::sys::{jintArray, jlong};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr;
use tokenizers::Tokenizer;
use unicode_normalization::UnicodeNormalization;

type ProbeResult<T> = Result<T, Box<dyn std::error::Error + Send + Sync>>;

fn spell(text: &str) -> String {
    text.nfc()
        .map(|value| value.to_string())
        .collect::<Vec<_>>()
        .join(" ")
}

fn head_tail(ids: &[u32], cap: usize, head_target: usize, tail_target: usize) -> Vec<u32> {
    if ids.len() <= cap {
        return ids.to_vec();
    }
    let head = head_target.min(cap.saturating_sub(tail_target));
    if head == 0 || head == cap {
        return ids[..cap].to_vec();
    }
    let tail = cap - head;
    ids[..head].iter().chain(&ids[ids.len() - tail..]).copied().collect()
}

fn encode(model: &Tokenizer, original: &str, corrected: &str, sentence: &str) -> ProbeResult<([u32; 128], [u32; 128])> {
    let edit = format!("Edit: {original} → {corrected} | {} → {}", spell(original), spell(corrected));
    let context = format!("Sentence: {sentence}");
    let edit_tokens = model.encode(edit, false)?;
    let context_tokens = model.encode(context, false)?;
    // Exact contract in tokenizer-contract.json for the shipped mmBERT model.
    let edit_ids = head_tail(edit_tokens.get_ids(), 128 - 3 - 32, 48, 16);
    let context_ids = head_tail(context_tokens.get_ids(), 128 - 3 - edit_ids.len(), 40, 24);
    let sequence = std::iter::once(2)
        .chain(edit_ids)
        .chain(std::iter::once(1))
        .chain(context_ids)
        .chain(std::iter::once(1));
    let mut ids = [0; 128];
    let mut mask = [0; 128];
    for (i, id) in sequence.enumerate() {
        ids[i] = id;
        mask[i] = 1;
    }
    Ok((ids, mask))
}

const MAX_UTF16_UNITS: usize = 65_536;

fn jni_guard<T, F: FnOnce() -> T>(fallback: T, f: F) -> T {
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(fallback)
}

fn allocate_utf16_units(len: usize) -> Option<Vec<u16>> {
    if len > MAX_UTF16_UNITS {
        return None;
    }
    let mut units = Vec::new();
    units.try_reserve_exact(len).ok()?;
    units.resize(len, 0u16);
    Some(units)
}

fn decode_bounded_utf16(units: &[u16]) -> Option<String> {
    if units.len() > MAX_UTF16_UNITS {
        return None;
    }
    Some(String::from_utf16_lossy(units))
}

fn utf8(env: &mut JNIEnv, text: &JCharArray) -> Option<String> {
    let len = usize::try_from(env.get_array_length(text).ok()?).ok()?;
    let mut units = allocate_utf16_units(len)?;
    env.get_char_array_region(text, 0, &mut units).ok()?;
    decode_bounded_utf16(&units)
}

fn open_tokenizer(path: &str) -> jlong {
    Tokenizer::from_file(path).map_or(0, |tokenizer| Box::into_raw(Box::new(tokenizer)) as jlong)
}

fn close_tokenizer(handle: jlong) {
    if handle != 0 {
        unsafe { drop(Box::from_raw(handle as *mut Tokenizer)); }
    }
}

#[no_mangle]
extern "system" fn Java_com_envi_wispr_dictionary_DictionaryTokenizer_openNative(
    mut env: JNIEnv, _instance: JObject, path: JCharArray,
) -> jlong {
    jni_guard(0, || {
        let Some(path) = utf8(&mut env, &path) else { return 0; };
        open_tokenizer(&path)
    })
}

#[no_mangle]
extern "system" fn Java_com_envi_wispr_dictionary_DictionaryTokenizer_encodeNative(
    mut env: JNIEnv, _instance: JObject, handle: jlong, original: JCharArray, corrected: JCharArray, sentence: JCharArray,
) -> jintArray {
    jni_guard(ptr::null_mut(), || {
        let Some(tokenizer) = (unsafe { (handle as *const Tokenizer).as_ref() }) else { return ptr::null_mut(); };
        let (Some(original), Some(corrected), Some(sentence)) =
            (utf8(&mut env, &original), utf8(&mut env, &corrected), utf8(&mut env, &sentence))
        else { return ptr::null_mut(); };
        let Ok((ids, mask)) = encode(tokenizer, &original, &corrected, &sentence) else { return ptr::null_mut(); };
        let mut result = [0i32; 256];
        for (slot, value) in result.iter_mut().zip(ids.into_iter().chain(mask)) {
            *slot = value as i32;
        }
        let Ok(array) = env.new_int_array(256) else { return ptr::null_mut(); };
        if env.set_int_array_region(&array, 0, &result).is_err() {
            return ptr::null_mut();
        }
        array.into_raw()
    })
}

#[no_mangle]
extern "system" fn Java_com_envi_wispr_dictionary_DictionaryTokenizer_closeNative(
    _env: JNIEnv, _instance: JObject, handle: jlong,
) {
    let _ = jni_guard((), || close_tokenizer(handle));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn jni_guard_traps_panic_and_open_close_fail_closed() {
        assert_eq!(jni_guard(0, || 42), 42);
        assert_eq!(jni_guard(0, || -> jlong { panic!("simulated jni open panic"); }), 0);
        let encode_fallback: jintArray = jni_guard(ptr::null_mut(), || -> jintArray {
            panic!("simulated jni encode panic");
        });
        assert!(encode_fallback.is_null());
        jni_guard((), || panic!("simulated jni close panic"));

        assert_eq!(open_tokenizer("/nonexistent/tokenizer.json"), 0);
        close_tokenizer(0);
    }

    #[test]
    fn utf16_input_respects_max_utf16_units_and_boundary_surrogates() {
        assert_eq!(MAX_UTF16_UNITS, 65_536);

        let exact_units = vec![b'a' as u16; MAX_UTF16_UNITS];
        assert_eq!(allocate_utf16_units(MAX_UTF16_UNITS).map(|v| v.len()), Some(MAX_UTF16_UNITS));
        let exact_decoded = decode_bounded_utf16(&exact_units).expect("exact 65_536 units must decode");
        assert_eq!(exact_decoded.len(), MAX_UTF16_UNITS);

        assert!(allocate_utf16_units(MAX_UTF16_UNITS + 1).is_none());
        assert!(allocate_utf16_units(70_000).is_none());
        assert!(decode_bounded_utf16(&vec![b'a' as u16; MAX_UTF16_UNITS + 1]).is_none());

        let mut boundary_pair = vec![b'a' as u16; MAX_UTF16_UNITS - 2];
        boundary_pair.extend_from_slice(&[0xD83D, 0xDE00]);
        let pair_decoded = decode_bounded_utf16(&boundary_pair).expect("surrogate pair inside 65_536 units must decode");
        assert!(pair_decoded.ends_with('😀'));

        let mut straddling_pair = vec![b'a' as u16; MAX_UTF16_UNITS - 1];
        straddling_pair.extend_from_slice(&[0xD83D, 0xDE00]);
        assert!(allocate_utf16_units(straddling_pair.len()).is_none());
        assert!(decode_bounded_utf16(&straddling_pair).is_none());

        let mut truncated_lone_high = vec![b'a' as u16; MAX_UTF16_UNITS - 1];
        truncated_lone_high.push(0xD83D);
        let lone_decoded = decode_bounded_utf16(&truncated_lone_high).expect("lone high surrogate at 65_535 must replace safely");
        assert!(lone_decoded.ends_with('\u{FFFD}'));
    }

    #[test]
    fn head_tail_handles_zero_exact_and_overflow_caps() {
        let ids: Vec<u32> = (1..=10).collect();
        assert_eq!(head_tail(&ids, 0, 4, 2), Vec::<u32>::new());
        assert_eq!(head_tail(&ids, 10, 4, 2), ids);
        assert_eq!(head_tail(&ids, 6, 4, 4), vec![1, 2, 7, 8, 9, 10]);
        assert_eq!(head_tail(&ids, 6, 4, 2), vec![1, 2, 3, 4, 9, 10]);
        assert_eq!(head_tail(&ids, 6, 2, 8), vec![1, 2, 3, 4, 5, 6]);
    }

    #[test]
    fn spell_normalizes_nfc_and_preserves_supplementary_chars() {
        assert_eq!(spell("e\u{0301}"), "é");
        assert_eq!(spell("a👍𠮟"), "a 👍 𠮟");
    }
}
