import io, sys

path = sys.argv[1]
lines = io.open(path, encoding='utf-8').read().split('\n')

# 找到替换区间：从 tick 的 javadoc 起，到旧 publishForClips 结束（'    // ==================== 发请求' 之前）
start = None
for i, ln in enumerate(lines):
    if 'public static void tick(ServerLevel level, BusinessManager manager)' in ln:
        # 往上找 javadoc 起点
        j = i - 1
        while j >= 0 and not lines[j].strip().startswith('/**'):
            j -= 1
        start = j if j >= 0 else i
        break
end = None
for i, ln in enumerate(lines):
    if '// ==================== 发请求 ====================' in ln:
        end = i
        break
if start is None or end is None:
    raise SystemExit('markers not found: %s %s' % (start, end))
print('replacing lines', start + 1, '..', end)

new = open(sys.argv[2], encoding='utf-8').read().rstrip('\n').split('\n')
out = lines[:start] + new + [''] + lines[end:]
io.open(path, 'w', encoding='utf-8', newline='\n').write('\n'.join(out))
print('done')
