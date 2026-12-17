// UTF-8 handling shared by the llama JNI bridge (Coradian's utf8.h, unchanged
// except for the namespace: Synapse reuses it as-is).
//
// Two jobs, both about the same bug: Korean is three bytes per syllable, and a
// byte-level tokenizer may hand a syllable over in pieces. Sending half a
// character to `NewStringUTF` turns it into `?`; that is where the `?鏡?` the
// user saw came from — a replacement mark beside a Hanja the model should never
// have written.
//
//  * `complete_prefix` says how much of a byte buffer ends on a codepoint
//    boundary, so a stream can hold back an unfinished character instead of
//    emitting replacement marks.
//  * `to_utf16`/`from_utf16` convert between UTF-8 and the UTF-16 a JNI string
//    actually is. `NewStringUTF` expects modified UTF-8 (CESU-8: no 4-byte
//    sequences), so an emoji or any supplementary character sent through it is
//    mangled even when the bytes were fine.
//
// Header-only and free of JNI types, so the same code is exercised by
// `tools/utf8_test.cpp` on the build host.

#ifndef SYNAPSE_UTF8_H
#define SYNAPSE_UTF8_H

#include <cstddef>
#include <cstdint>
#include <string>

namespace synapse {
namespace utf8 {

/** Bytes in a UTF-8 sequence that starts with `lead` (1 for an invalid lead). */
inline size_t sequence_length(unsigned char lead) {
    if (lead < 0x80) return 1;
    if ((lead & 0xE0) == 0xC0) return 2;
    if ((lead & 0xF0) == 0xE0) return 3;
    if ((lead & 0xF8) == 0xF0) return 4;
    return 1;
}

/**
 * Length of the longest prefix of `bytes` that ends on a codepoint boundary.
 *
 * A trailing incomplete sequence (1 to 3 continuation bytes after a lead byte)
 * is excluded; everything before it is safe to decode. Bytes that are not a
 * valid sequence at all are left in the prefix — they are the model's mistake,
 * and waiting for more bytes will not fix them.
 */
inline size_t complete_prefix(const std::string & bytes) {
    const size_t end = bytes.size();
    size_t i = end;
    size_t continuation = 0;
    while (i > 0 && continuation < 3) {
        const unsigned char c = static_cast<unsigned char>(bytes[i - 1]);
        if ((c & 0xC0) == 0x80) {
            --i;
            ++continuation;
            continue;
        }
        const size_t need = sequence_length(c);
        const size_t start = i - 1;
        const size_t have = end - start;
        return have >= need ? end : start;
    }
    return end;
}

/** Decodes complete UTF-8 sequences in `bytes` to UTF-16, stopping at a partial one. */
inline std::u16string to_utf16(const std::string & bytes) {
    std::u16string out;
    out.reserve(bytes.size());
    for (size_t i = 0; i < bytes.size();) {
        const unsigned char lead = static_cast<unsigned char>(bytes[i]);
        if ((lead & 0xC0) == 0x80) {
            ++i;  // stray continuation byte
            continue;
        }
        const size_t need = sequence_length(lead);
        if (i + need > bytes.size()) break;  // incomplete tail
        uint32_t code = need == 1 ? lead : (lead & (0x7F >> need));
        bool valid = true;
        for (size_t k = 1; k < need; ++k) {
            const unsigned char c = static_cast<unsigned char>(bytes[i + k]);
            if ((c & 0xC0) != 0x80) {
                valid = false;
                break;
            }
            code = (code << 6) | (c & 0x3F);
        }
        if (!valid) {
            // Not a sequence: skip one byte rather than emit a mark for it.
            ++i;
            continue;
        }
        i += need;
        if (code < 0x10000) {
            out.push_back(static_cast<char16_t>(code));
        } else {
            code -= 0x10000;
            out.push_back(static_cast<char16_t>(0xD800 + (code >> 10)));
            out.push_back(static_cast<char16_t>(0xDC00 + (code & 0x3FF)));
        }
    }
    return out;
}

/** Encodes UTF-16 (JNI string units) as UTF-8; an unpaired surrogate becomes U+FFFD. */
inline std::string from_utf16(const char16_t * units, size_t count) {
    std::string out;
    out.reserve(count * 3);
    for (size_t i = 0; i < count; ++i) {
        uint32_t code = units[i];
        if (code >= 0xD800 && code <= 0xDBFF && i + 1 < count &&
            units[i + 1] >= 0xDC00 && units[i + 1] <= 0xDFFF) {
            code = 0x10000 + ((code - 0xD800) << 10) + (units[i + 1] - 0xDC00);
            ++i;
        } else if (code >= 0xD800 && code <= 0xDFFF) {
            code = 0xFFFD;
        }
        if (code < 0x80) {
            out.push_back(static_cast<char>(code));
        } else if (code < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (code >> 6)));
            out.push_back(static_cast<char>(0x80 | (code & 0x3F)));
        } else if (code < 0x10000) {
            out.push_back(static_cast<char>(0xE0 | (code >> 12)));
            out.push_back(static_cast<char>(0x80 | ((code >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (code & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (code >> 18)));
            out.push_back(static_cast<char>(0x80 | ((code >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((code >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (code & 0x3F)));
        }
    }
    return out;
}

}  // namespace utf8
}  // namespace synapse

#endif  // CORADIAN_UTF8_H
