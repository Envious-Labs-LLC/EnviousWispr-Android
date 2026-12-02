use jni::objects::{JObject, JCharArray};
use jni::sys::{jintArray, jlong};
use jni::JNIEnv;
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

fn utf8(env: &mut JNIEnv, text: &JCharArray) -> Option<String> {
    let mut units = vec![0; env.get_array_length(text).ok()? as usize];
    env.get_char_array_region(text, 0, &mut units).ok()?;
    Some(String::from_utf16_lossy(&units))
}

#[no_mangle]
extern "system" fn Java_com_envi_wispr_dictionary_DictionaryTokenizer_openNative(
    mut env: JNIEnv, _instance: JObject, path: JCharArray,
) -> jlong {
    let Some(path) = utf8(&mut env, &path) else { return 0; };
    Tokenizer::from_file(path).map_or(0, |tokenizer| Box::into_raw(Box::new(tokenizer)) as jlong)
}

#[no_mangle]
extern "system" fn Java_com_envi_wispr_dictionary_DictionaryTokenizer_encodeNative(
    mut env: JNIEnv, _instance: JObject, handle: jlong, original: JCharArray, corrected: JCharArray, sentence: JCharArray,
) -> jintArray {
    let Some(tokenizer) = (unsafe { (handle as *const Tokenizer).as_ref() }) else { return ptr::null_mut(); };
    let (Some(original), Some(corrected), Some(sentence)) =
        (utf8(&mut env, &original), utf8(&mut env, &corrected), utf8(&mut env, &sentence))
    else { return ptr::null_mut(); };
    let Ok((ids, mask)) = encode(tokenizer, &original, &corrected, &sentence) else { return ptr::null_mut(); };
    let mut result = [0; 256];
    for (slot, value) in result.iter_mut().zip(ids.into_iter().chain(mask)) {
        *slot = value as i32;
    }
    let Ok(array) = env.new_int_array(256) else { return ptr::null_mut(); };
    if env.set_int_array_region(&array, 0, &result).is_err() {
        return ptr::null_mut();
    }
    array.into_raw()
}

#[no_mangle]
extern "system" fn Java_com_envi_wispr_dictionary_DictionaryTokenizer_closeNative(
    _env: JNIEnv, _instance: JObject, handle: jlong,
) {
    if handle != 0 {
        unsafe { drop(Box::from_raw(handle as *mut Tokenizer)); }
    }
}
