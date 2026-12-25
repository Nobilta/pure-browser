#!/usr/bin/env python3
"""Keep English/Chinese app messages and their formatting arguments in sync."""
from pathlib import Path
import re
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "app/src/main/res"


def strings(folder, res=RES):
    root = ET.parse(res / folder / "strings.xml").getroot()
    values = {}
    for item in root.findall("string"):
        name = item.attrib["name"]
        assert name not in values, "Duplicate string: " + name
        values[name] = (item.text or "", item.attrib.get("formatted", "true"))
    for plural in root.findall("plurals"):
        name = plural.attrib["name"]
        assert "plurals/" + name not in values, "Duplicate plurals: " + name
        forms = {}
        for item in plural.findall("item"):
            quantity = item.attrib["quantity"]
            assert quantity not in forms, f"Duplicate plural quantity: {name} ({quantity})"
            forms[quantity] = item.text or ""
        assert "other" in forms, "Plural missing default: " + name
        expected = sorted(re.findall(r"%\d+\$[sdif]", forms["other"]))
        for quantity, value in forms.items():
            if folder == "values":
                assert not re.search(r"[\u3400-\u9fff]", value), f"Chinese in English resource: {name} ({quantity})"
            assert sorted(re.findall(r"%\d+\$[sdif]", value)) == expected, "Plural format differs: " + name
            assert not re.search(r"%(?!%|\d+\$[sdif])", value.replace("%%", "")), \
                f"Unescaped percent in plural: {name} ({quantity})"
        values["plurals/" + name] = (forms["other"], "true")
    return values


def check(res=RES):
    english = strings("values", res)
    chinese = {folder: strings(folder, res) for folder in ("values-zh", "values-b+zh+Hant")}
    for folder, translated in chinese.items():
        assert english.keys() == translated.keys(), "Resource keys differ: " + folder
    # Language choices use native names so users can recover from an unfamiliar UI language.
    native_language_names = {"app_language_simplified": "简体中文", "app_language_traditional": "繁體中文"}
    for name, (text, formatted) in english.items():
        if name in native_language_names:
            assert text == native_language_names[name]
            assert all(translated[name][0] == text for translated in chinese.values())
        else:
            assert not re.search(r"[\u3400-\u9fff]", text), "Chinese in English resource: " + name
        for folder, translated in chinese.items():
            other, other_formatted = translated[name]
            assert formatted == other_formatted, "Formatting mode differs: " + folder + "/" + name
            if formatted == "false":
                continue
            arguments = lambda value: sorted(re.findall(r"%\d+\$[sdif]", value))
            assert arguments(text) == arguments(other), "Format arguments differ: " + folder + "/" + name
            for value in (text, other):
                assert not re.search(r"%(?!%|\d+\$[sdif])", value.replace("%%", "")), "Unescaped percent: " + name

    print(f"PASS: {len(english)} English, Simplified Chinese and Traditional Chinese resources with matching format arguments")


if __name__ == "__main__":
    check()
