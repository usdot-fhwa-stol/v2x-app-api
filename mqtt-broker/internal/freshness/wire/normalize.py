"""Normalize asn1jvm 2.0 clock readers after regeneration, before gofmt."""
import re
from pathlib import Path

WIRE = Path(__file__).resolve().parent
RUNTIME = WIRE.parents[2] / "third_party/asn1go-runtime"


def normalize_readers(source):
    source = re.sub(r"\bRead\w+UPER\b", lambda m: m[0].replace("_", ""), source)
    source = re.sub(r"&& !\((rt\.Int[^\n]+) == 0\)", r"&& \1 != 0", source)
    alphabet = next(value for value in re.findall(r'"(?:\\.|[^"\\])*"', source)
                    if value.startswith(r'"\x00\x01'))
    constants = {"ia5Alphabet": alphabet,
                 "invalidChoice": '"invalid UPER choice index"',
                 "invalidSubtype": '"value violates its ASN.1 subtype constraint"'}
    for name, literal in constants.items():
        source = source.replace(literal, name)
    declarations = "\n".join(f"const {name} = {literal}" for name, literal in constants.items())
    source = source.replace("\nfunc ", f"\n{declarations}\n\nfunc ", 1)
    start = source.index("if present3&int64(32768)", source.index("func ReadExtrasSequenceOtherUPER"))
    end = source.index("if extensions2", start)
    fields = ",".join("&sequence1." + ch for ch in "ABCDEFGHIJKLMNOP")
    return source[:start] + """
    for i, field := range []**Price{""" + fields + """} {
        if present3 & (1 << (15-i)) != 0 {
            state.Push(string(rune('a'+i)))
            *field = rt.Ptr(ReadPriceUPER(state, bits))
            state.Pop()
        }
    }
    """ + source[end:]


def normalize_runtime(source):
    source = re.sub(r"\bany\b", "hasAddition", source)
    start = source.index("if width == 0", source.index("func ReadCharacters"))
    end = source.index("permitted :=", start)
    reserve = source[start:end].replace('return ""', 'return false')
    source = source[:start] + 'if !reserveCharacters(b,length,width) {return ""}\n' + source[end:]
    start = source.index("if numbered {", source.index("func WriteCharacters"))
    end = source.index("if number < 0", start)
    source = source[:start] + """if numbered {
        number = int64(slices.Index(permitted,ch))
    }
    """ + source[end:]
    return source.replace("import (", 'import (\n"slices"', 1) + """
func reserveCharacters(b *Buffer, length,width int64)bool {
""" + reserve + """
return true
}
"""


if __name__ == "__main__":
    for path, transform in ((WIRE / "uper.go", normalize_readers),
                            (RUNTIME / "uper.go", normalize_runtime),
                            (RUNTIME / "values.go", lambda s: s.replace("value string, alphabet string", "value, alphabet string"))):
        path.write_text(transform(path.read_text(encoding="utf-8")), encoding="utf-8")

