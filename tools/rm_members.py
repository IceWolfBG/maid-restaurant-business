"""按「方法名」精确删除 Java 成员（含前置注解/javadoc），用于清理死代码。

用法：python tools/rm_members.py <src_root> <file_rel> <name1> <name2> ...
只删除形如「4 空格缩进 + 修饰符 + 返回类型 + 名字(」的**定义**，不会误删调用点。
"""
import re
import sys
import os

MODS = r'(?:public|protected|private)'


def find_def(lines, name):
    pat = re.compile(r'^\s{4}' + MODS + r'\s[^\n]*\b' + re.escape(name) + r'\s*\(')
    for i, line in enumerate(lines):
        if pat.match(line) and '=' not in line.split(name)[0]:
            return i
    return -1


def block_end(lines, start):
    """从 start 行开始找花括号配对的结束行号（含）。"""
    depth = 0
    seen = False
    for i in range(start, len(lines)):
        for ch in lines[i]:
            if ch == '{':
                depth += 1
                seen = True
            elif ch == '}':
                depth -= 1
                if seen and depth == 0:
                    return i
    return -1


def strip_leading_comments(lines, start):
    """把紧贴方法定义的注解 / javadoc 一起带走。"""
    i = start - 1
    while i >= 0:
        s = lines[i].strip()
        if s.startswith('@'):
            i -= 1
            continue
        if s.endswith('*/'):
            while i >= 0 and not lines[i].strip().startswith('/*'):
                i -= 1
            i -= 1
            continue
        break
    return i + 1


def main():
    root, rel = sys.argv[1], sys.argv[2]
    names = sys.argv[3:]
    path = os.path.join(root, rel.replace('/', os.sep))
    with open(path, encoding='utf-8', newline='') as f:
        text = f.read()
    lines = text.split('\n')
    removed = []
    for name in names:
        start = find_def(lines, name)
        if start < 0:
            print(f'  MISS {rel}: {name}')
            continue
        end = block_end(lines, start)
        if end < 0:
            print(f'  UNBALANCED {rel}: {name}')
            continue
        first = strip_leading_comments(lines, start)
        # 吃掉方法后面的一个空行，避免留下双空行
        tail = end + 1
        if tail < len(lines) and lines[tail].strip() == '':
            tail += 1
        removed.append((first, tail, name))
    for first, tail, name in sorted(removed, reverse=True):
        del lines[first:tail]
        print(f'  removed {rel}: {name}  ({tail - first} 行)')
    with open(path, 'w', encoding='utf-8', newline='') as f:
        f.write('\n'.join(lines))


if __name__ == '__main__':
    main()
