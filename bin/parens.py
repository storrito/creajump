#!/usr/bin/env python3
"""Says where a ClojureScript file's brackets stop matching: the compiler
names only the place it noticed. `bin/parens.py` checks src/ and test/."""
import glob
import sys


def check(path):
    text = open(path).read()
    stack, i, line = [], 0, 1
    while i < len(text):
        c = text[i]
        if c == "\n":
            line += 1
        if c == ";":
            while i < len(text) and text[i] != "\n":
                i += 1
            continue
        if c == "\\":
            i += 2
            continue
        if c == '"':
            i += 1
            while i < len(text) and text[i] != '"':
                if text[i] == "\\":
                    i += 1
                if text[i] == "\n":
                    line += 1
                i += 1
            i += 1
            continue
        if c in "([{":
            stack.append((c, line))
        elif c in ")]}":
            if not stack:
                return f"{path}:{line}: a {c} too many"
            opened, at = stack.pop()
            if "([{".index(opened) != ")]}".index(c):
                return f"{path}:{line}: {c} closes the {opened} of line {at}"
        i += 1
    if stack:
        return f"{path}:{stack[-1][1]}: the {stack[-1][0]} is never closed"
    return None


paths = sys.argv[1:] or glob.glob("src/**/*.cljs", recursive=True) + glob.glob("test/**/*.cljs", recursive=True)
problems = [p for p in map(check, paths) if p]
print("\n".join(problems) if problems else "brackets match")
sys.exit(1 if problems else 0)
