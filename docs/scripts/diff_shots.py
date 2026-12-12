"""截图像素比对 —— 证明「只改代码组织，没改视觉」

用法：
    python docs/scripts/diff_shots.py shots-before shots-after [--threshold 0.0005]

原理：同一后端、同一份数据，改造前/后各截全页图；逐像素比较 RGBA。
      阈值按「差异像素占比」判定，默认 0.05%（450K 像素约 225 px，
      用于容忍字体抗锯齿与亚像素排版噪声）。

输出：逐页 DIFF/OK 明细，并在差异超阈值时导出 diff 图，便于肉眼定位。
"""
import sys
from pathlib import Path

from PIL import Image, ImageChops


def diff(a_path: Path, b_path: Path, out_dir: Path, threshold: float) -> tuple[str, float, str]:
    a = Image.open(a_path).convert('RGBA')
    b = Image.open(b_path).convert('RGBA')
    if a.size != b.size:
        return 'SIZE', 1.0, f'{a.size} vs {b.size}'
    total = a.size[0] * a.size[1]
    delta = ImageChops.difference(a, b)
    # 任意通道变化超过 8 灰度才计入（再低都是渲染噪声）
    mask = delta.convert('L').point(lambda v: 255 if v > 8 else 0)
    changed = sum(1 for v in mask.getdata() if v)
    ratio = changed / total
    note = f'{changed} px / {total} = {ratio:.4%}'
    if ratio > threshold:
        out_dir.mkdir(parents=True, exist_ok=True)
        mask.save(out_dir / f'{a_path.stem}_diff.png')
        return 'DIFF', ratio, note
    return 'OK', ratio, note


def main() -> int:
    args = [a for a in sys.argv[1:] if not a.startswith('--')]
    threshold = 0.0005
    for i, a in enumerate(sys.argv):
        if a == '--threshold':
            threshold = float(sys.argv[i + 1])
    if len(args) < 2:
        print('用法: python docs/scripts/diff_shots.py <before目录> <after目录>')
        return 2
    before, after = Path(args[0]), Path(args[1])
    out_dir = after.parent / (after.name + '_diff')
    fails = 0
    names = sorted(p.stem for p in before.glob('*.png') if not p.stem.endswith('_diff'))
    for name in names:
        b = after / f'{name}.png'
        if not b.exists():
            print(f'  ?  {name}: 缺失改造后截图')
            fails += 1
            continue
        status, _, note = diff(before / f'{name}.png', b, out_dir, threshold)
        flag = '✓' if status == 'OK' else '✗'
        print(f'  {flag}  {name}: {status} {note}')
        if status != 'OK':
            fails += 1
    print(f'\n视觉比对：{len(names) - fails}/{len(names)} 页零差异')
    if fails:
        print(f'diff 图已导出到 {out_dir}')
    return 0 if fails == 0 else 1


if __name__ == '__main__':
    sys.exit(main())
