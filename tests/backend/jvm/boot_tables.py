"""Independent, source-level oracle for the data directly after boot TaskInit."""
import re


def literals(source, array_pattern, array_literals):
    rows = []
    for name in ("FontStd.HC", "FontCyrillic.HC"):
        matches = re.findall(r"\bU64\s+" + array_pattern, source(name))
        if len(matches) != 1:
            raise ValueError(f"Missing font declaration: {name}")
        sym, count, elements = matches[0]
        rows.extend(array_literals([(sym, count, elements.rstrip().removesuffix(","))], 8))

    # The source contains packed HolyC structs, not C ABI structs. Bool
    # is defined as U64: ignoring this would put several pointers off by 35 bytes.
    kernel = source("KernelA.HH")
    numbers = {n: int(v, 0) for n, v in re.findall(
        r"^#define\s+(\w+)[ \t]+(-?0[xX][\da-fA-F]+|-?\d+)[ \t]*$", kernel, re.M)}
    if not re.search(r"^#define\s+Bool\s+U64\s*$", kernel, re.M):
        raise ValueError("Unexpected HolyC Bool type")
    structs = source("CInit.HC")
    if not re.search(r"class\s+CInternalType\s*\{\s*I8\s+type,size,\*name;\s*\}", structs):
        raise ValueError("CInternalType layout changed")
    if not re.search(r"class\s+CIntermediateStruct\s*\{\s*U8\s+arg_cnt,res_cnt,type;\s*"
                     r"Bool\s+fpop,not_const,pad\[3\];\s*U8\s*\*name;\s*\}", source("CompilerA.HH")):
        raise ValueError("CIntermediateStruct layout changed")

    for name, count, widths, pattern in (
            ("internal_types_table", "INTERNAL_TYPES_NUM", (1, 1, 8), r'(\w+)\s*,\s*(\w+)\s*,\s*"([^"]+)"'),
            ("intermediate_code_table", "IC_ICS_NUM", (1, 1, 1, 8, 8, 8, 8, 8, 8),
             r'(\w+),(\w+),(\w+),(\w+),(\w+),\{(\w+),(\w+),(\w+)\},"([^"]+)"')):
        declaration = re.search(r"\b"+name+r"\["+count+r"\]\s*=\s*\{(.*?)\};", structs, re.S)
        if declaration is None:
            raise ValueError(f"Missing {name}")
        body = re.sub(r"\s+", "", declaration[1]).removesuffix(",")
        entries = re.findall(r"\{("+pattern+r")\}", body)
        if ",".join("{"+row[0]+"}" for row in entries) != body or len(entries) != numbers[count]:
            raise ValueError(f"Unexpected declaration of {name}")
        size = len(entries)*sum(widths)
        offset = 0
        for row in entries:
            for i, (token, width) in enumerate(zip(row[1:], widths)):
                if i == len(widths)-1:
                    bits = token.encode("ascii") + b"\0"
                else:
                    value = numbers[token] if token in numbers else int(token, 0)
                    bits = value & ((1 << (width*8))-1)
                rows.append((name, offset, width, bits, size))
                offset += width

    lex = source("Lex.HC")
    if not re.search(r"\bU32\s+lex_zeros\s*=\s*0;", lex):
        raise ValueError("lex_zeros changed")
    rows.append(("lex_zeros", 0, 4, 0, 4))
    decl = re.search(r"cmp_type_flags_src_code\[\(DOCT_TYPES_NUM\+63\)/64\]\s*=\s*\{([^}]+)\};", lex)
    if not decl or not 1 <= numbers["DOCT_TYPES_NUM"] <= 64:
        raise ValueError("cmp_type_flags_src_code layout changed")
    bits = 0
    for term in decl[1].split("|"):
        match = re.fullmatch(r"1\s*<<\s*(DOCT_\w+)", term.strip())
        if not match:
            raise ValueError(f"Unexpected doc-entry mask: {term}")
        bits |= 1 << numbers[match[1]]
    rows.append(("cmp_type_flags_src_code", 0, 8, bits, 8))
    return rows
