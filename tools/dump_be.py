import sys, json
sys.path.insert(0, '.')
from read_be import read_chunk

path = sys.argv[1]
for cx in range(int(sys.argv[2]), int(sys.argv[3]) + 1):
    for cz in range(int(sys.argv[4]), int(sys.argv[5]) + 1):
        try:
            ch = read_chunk(path, cx, cz)
        except Exception as e:
            continue
        if not ch:
            continue
        for be in ch.get('block_entities', []) or []:
            bid = be.get('id', '?')
            if 'maidrestaurant' in bid or 'ordertocook' in bid:
                print(f"{bid} @ {be.get('x')},{be.get('y')},{be.get('z')}")
                if 'schedule_board' in bid or 'order_clip' in bid:
                    print("   ", json.dumps(be, ensure_ascii=False, default=str))
