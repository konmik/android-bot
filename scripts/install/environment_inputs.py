import re
import struct

PREFIX = "data/data/com.termux/files/usr/"


def library_name(name):
    return re.sub(r"\.so(?:\..*)?$", ".so", name)


def normalize_elf(payload):
    result = bytearray(payload)
    if result[:6] != b"\x7fELF\x02\x01":
        raise ValueError("Expected a little-endian 64-bit ELF binary")
    program_offset = struct.unpack_from("<Q", result, 32)[0]
    entry_size, entry_count = struct.unpack_from("<HH", result, 54)
    segments = [
        struct.unpack_from("<IIQQQQQQ", result, program_offset + i * entry_size)
        for i in range(entry_count)
    ]
    dynamic = next(segment for segment in segments if segment[0] == 2)
    entries = [
        struct.unpack_from("<qQ", result, i)
        for i in range(dynamic[2], dynamic[2] + dynamic[5], 16)
    ]
    string_address = next(value for tag, value in entries if tag == 5)
    segment = next(
        segment
        for segment in segments
        if segment[0] == 1 and segment[3] <= string_address < segment[3] + segment[5]
    )
    string_offset = segment[2] + string_address - segment[3]
    needed = []
    for tag, value in entries:
        if tag not in (1, 14):
            continue
        start = string_offset + value
        end = result.index(0, start)
        original = result[start:end].decode()
        replacement = library_name(original)
        result[start:end] = replacement.encode().ljust(end - start, b"\0")
        if tag == 1:
            needed.append(replacement)
    return bytes(result), needed
