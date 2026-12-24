"""Prints a Markdown report as GitHub notice annotations, one per ## section (the text before the first one titled
by the # heading), as the API returns annotations without a login, unlike the job log and summary. Sections are split
at rows into notices of at most 4000 characters, as GitHub cuts a notice after 4096 characters.

Usage: python3 notices.py <report.md>; GitHub keeps 10 notices per step, so print the output in steps of 10 lines.
"""
import re
import sys

text = open(sys.argv[1]).read()
head, *sections = re.split(r'\n(?=## )', text)
if head.startswith('# '):
    sections.insert(0, head)
for section in sections:
    title, _, body = section.partition('\n')
    if not body.strip():
        continue
    title = title.lstrip('#').strip().replace(',', ';').replace(':', '')
    parts, part = [], ''
    for row in body.strip().split('\n'):
        if part and len(part) + len(row) + 1 > 4000:
            parts.append(part)
            part = ''
        part += ('\n' if part else '') + row
    parts.append(part)
    for i, part in enumerate(parts):
        suffix = f' ({i + 1}/{len(parts)})' if len(parts) > 1 else ''
        part = part.replace('%', '%25').replace('\r', '').replace('\n', '%0A')
        print(f'::notice title={title}{suffix}::{part}')
