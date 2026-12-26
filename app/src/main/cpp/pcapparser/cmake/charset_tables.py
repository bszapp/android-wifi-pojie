"""Build read-only HTTP decoder tables from the host's standard text codecs."""
import codecs
from encodings.aliases import aliases
from pathlib import Path
import sys


SINGLE = ("ascii latin1 koi8_r koi8_u mac_roman mac_cyrillic cp037 cp437 cp500 cp737 cp775 cp850 "
          "cp852 cp855 cp857 cp858 cp860 cp861 cp862 cp863 cp864 cp865 cp866 cp869 cp874 tis_620").split()
SINGLE += [f"cp{n}" for n in range(1250, 1259)]
SINGLE += [f"iso8859_{n}" for n in range(2, 17) if n != 12]
DOUBLE = "gb2312 gbk gb18030 big5 cp950 shift_jis cp932 euc_jp euc_kr cp949".split()
UNICODE = "utf8 utf_8_sig utf16 utf_16_le utf_16_be utf32 utf_32_le utf_32_be".split()


def table(out, key, values):
    print(f"constexpr uint16_t {key}[] = {{", file=out)
    for i in range(0, len(values), 24):
        print(",".join(map(str, values[i:i+24])) + ",", file=out)
    print("};", file=out)


def character(data, codec):
    value = data.decode(codec, errors="replace")
    return ord(value) if len(value) == 1 else 0xfffd


def dbcs(out, codec):
    # A surrogate cannot be a decoded character. Use it to refer to a 256-entry row.
    single = [character(bytes([b]), codec) for b in range(256)]
    pairs = []
    if codec in DOUBLE:
        for b in range(128, 256):
            if single[b] != 0xfffd:
                continue
            row = [character(bytes([b, trail]), codec) for trail in range(256)]
            if any(c != 0xfffd for c in row):
                single[b] = 0xd800 + len(pairs) // 256
                pairs.extend(row)
    table(out, codec + "_single", single)
    if pairs:
        table(out, codec + "_pairs", pairs)
    return codec + "_single, " + (codec + "_pairs" if pairs else "nullptr")


def ranges(out):
    print("constexpr struct { uint32_t first, last, code; } gb_ranges[] = {", file=out)
    start = base = None
    for i in range(126 * 10 * 126 * 10):
        raw = bytes([129 + i // 12600, 48 + i // 1260 % 10, 129 + i // 10 % 126, 48 + i % 10])
        try:
            code = ord(raw.decode("gb18030"))
        except UnicodeDecodeError:
            code = None
        if start is not None and code != base + i - start:
            print(f"{{{start},{i-1},{base}}},", file=out)
            start = None
        if start is None and code is not None:
            start, base = i, code
    if start is not None:
        print(f"{{{start},{i},{base}}},", file=out)
    print("};", file=out)


def generate(out):
    definitions = {}
    for codec in SINGLE + DOUBLE + UNICODE:
        key = codecs.lookup(codec).name
        definitions[key] = dbcs(out, codec) if codec not in UNICODE else "nullptr, nullptr"
    table(out, "jis0212", [character(bytes([143, b, c]), "euc_jp")
                           for b in range(161, 255) for c in range(161, 255)])
    ranges(out)
    names = {"latin-1": "iso8859-1"}
    for name in sorted(set(aliases).union(definitions, SINGLE, DOUBLE, UNICODE)):
        try:
            canonical = codecs.lookup(name).name
        except LookupError:
            continue
        if canonical in definitions:
            names[name.replace('_', '-')] = canonical
    print("constexpr Charset charsets[] = {", file=out)
    for name, canonical in sorted(names.items()):
        print(f'{{"{name}", "{canonical}", {definitions[canonical]}}},', file=out)
    print("};", file=out)


if __name__ == "__main__":
    with Path(sys.argv[1]).open("w", encoding="ascii") as output:
        generate(output)
