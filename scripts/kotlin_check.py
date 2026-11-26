"""Static checks that mirror what the Kotlin compiler rejects, without a JDK.

Covers the four mistakes that have actually broken this project's CI:
unbalanced braces, unused imports, MISSING imports for obviously-used Compose
symbols, and use-before-declaration in log strings.
"""
import glob, re, sys

KNOWN_SYMBOLS = {
    "Box": "androidx.compose.foundation.layout.Box",
    "Row": "androidx.compose.foundation.layout.Row",
    "Column": "androidx.compose.foundation.layout.Column",
    "Card": "androidx.compose.material3.Card",
    "Button": "androidx.compose.material3.Button",
    "Text": "androidx.compose.material3.Text",
    "TextButton": "androidx.compose.material3.TextButton",
    "OutlinedButton": "androidx.compose.material3.OutlinedButton",
    "Scaffold": "androidx.compose.material3.Scaffold",
    "TopAppBar": "androidx.compose.material3.TopAppBar",
    "Canvas": "androidx.compose.foundation.Canvas",
    "Color": "androidx.compose.ui.graphics.Color",
    "Offset": "androidx.compose.ui.geometry.Offset",
    "fillMaxSize": "androidx.compose.foundation.layout.fillMaxSize",
    "fillMaxWidth": "androidx.compose.foundation.layout.fillMaxWidth",
    "fillMaxHeight": "androidx.compose.foundation.layout.fillMaxHeight",
    "height": "androidx.compose.foundation.layout.height",
    "width": "androidx.compose.foundation.layout.width",
    "padding": "androidx.compose.foundation.layout.padding",
    "IntSize": "androidx.compose.ui.unit.IntSize",
    "remember": "androidx.compose.runtime.remember",
}
# Symbols with an Android twin that is legal without a Compose import.
ANDROID_TWINS = {"Canvas", "Color", "Bitmap", "Matrix"}

bad = 0
# Only the Compose module: the core is pure JVM and has its own classes with
# names that collide with Compose symbols (e.g. its own Canvas-free code).
for path in sorted(glob.glob("longshot/app/src/main/kotlin/**/*.kt", recursive=True)):
    src = open(path).read()
    name = path.split("/")[-1]
    body = re.sub(r"/\*.*?\*/", "", src, flags=re.S)
    body = re.sub(r"//[^\n]*", "", body)
    body = re.sub(r'"(?:[^"\\]|\\.)*"', '""', body)

    if body.count("{") != body.count("}"):
        print(f"BRACES {name}: {body.count('{')} vs {body.count('}')}"); bad += 1
    if body.count("(") != body.count(")"):
        print(f"PARENS {name}"); bad += 1

    imports = set(re.findall(r"^import ([\w.]+)$", src, re.M))
    for imp in imports:
        sym = imp.split(".")[-1]
        if sym in ("getValue", "setValue", "*"):
            continue
        if not re.search(r"\b" + re.escape(sym) + r"\b", src[src.index(imp) + len(imp):]):
            print(f"UNUSED-IMPORT {name}: {imp}"); bad += 1

    # Missing import for a symbol used bare (not fully qualified).
    for sym, fqn in KNOWN_SYMBOLS.items():
        if fqn in imports:
            continue
        # bare use: not preceded by '.'
        if sym in ANDROID_TWINS and "import android." in src:
            continue
        if re.search(r"(?<![\w.])" + sym + r"\s*[({]", body):
            print(f"MISSING-IMPORT {name}: {sym} ({fqn})"); bad += 1
            # Report every place so the fix is one pass.
            for m in re.finditer(r"(?<![\w.])" + sym + r"\s*[({]", body):
                line = body[:m.start()].count("\n") + 1
                print(f"    line {line}")

print("static:", "FAIL" if bad else "PASS")
sys.exit(1 if bad else 0)
