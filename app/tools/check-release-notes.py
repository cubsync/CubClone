#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
发行说明双语自检：docs/releases/*.md 必须中文在前、`---` 分隔、英文在后。

依据 docs/VERSIONING.md「发布说明」：
  - 面向用户：只写下载什么、能做什么、修了什么、要注意什么。
  - 中英双语：中文在前、`---` 分隔、英文在后。

为什么单独一个脚本：0.8.0 及以前每个版本都按这条写，0.8.1 漏了英文段才被发现。
把它挂进构建前自检，下次漏写直接拦住。
"""
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
REL_DIR = os.path.join(ROOT, 'docs', 'releases')

CJK = re.compile(r'[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff\u3000-\u303f\uff00-\uffef]')
RULE = re.compile(r'^---\s*$')
HEAD = re.compile(r'^##\s+\S')


def notes():
    if not os.path.isdir(REL_DIR):
        return []
    try:
        out = subprocess.check_output(['git', 'ls-files', '-z', '--', 'docs/releases/*.md'],
                                      cwd=ROOT)
        return sorted(os.path.join(ROOT, f)
                      for f in out.decode('utf-8').split('\0') if f)
    except Exception:
        return sorted(os.path.join(REL_DIR, f)
                      for f in os.listdir(REL_DIR) if f.endswith('.md'))


def check(path):
    rel = os.path.relpath(path, ROOT).replace('\\', '/')
    lines = open(path, encoding='utf-8').read().splitlines()
    cuts = [i for i, ln in enumerate(lines) if RULE.match(ln)]
    if len(cuts) != 1:
        return ['%s  `---` 分隔行应有且只有一行，实际 %d 行' % (rel, len(cuts))]
    i = cuts[0]
    zh, en = lines[:i], lines[i + 1:]
    bad = []

    def body_ok(part):
        return sum(1 for ln in part if ln.strip()) >= 2 and any(HEAD.match(ln) for ln in part)

    if not body_ok(zh):
        bad.append('%s  中文段缺标题或内容（分隔线之前）' % rel)
    if not body_ok(en):
        bad.append('%s  英文段缺标题或内容（分隔线之后）' % rel)
    if not CJK.search('\n'.join(zh)):
        bad.append('%s  中文段没有中文 —— 顺序反了？中文在前、英文在后' % rel)
    for n, ln in enumerate(en, i + 2):
        m = CJK.search(ln)
        if m:
            bad.append('%s:%d  英文段出现中文「%s」—— 漏翻\n    %s'
                       % (rel, n, m.group(0), ln.strip()[:100]))
    return bad


def main():
    bad, n = [], 0
    files = [os.path.abspath(p) for p in sys.argv[1:]] or notes()
    for p in files:
        n += 1
        bad += check(p)
    if bad:
        print('发行说明双语自检失败（%d 处）：' % len(bad))
        for b in bad:
            print('  ' + b)
        print('  规则见 docs/VERSIONING.md「发布说明」')
        return 1
    print('发行说明双语自检通过（%d 份）' % n)
    return 0


if __name__ == '__main__':
    sys.exit(main())
