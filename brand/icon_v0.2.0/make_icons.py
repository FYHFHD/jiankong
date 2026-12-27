from PIL import Image, ImageDraw
import numpy as np, os

ROOT = os.path.dirname(os.path.abspath(__file__))
RAW = os.path.join(ROOT, 'emblem_raw.png')
RES = os.path.abspath(os.path.join(ROOT, '..', '..', 'client', 'res'))

def load_crop():
    im = Image.open(RAW).convert('RGBA')
    a = np.array(im)[:, :, 3]
    ys, xs = np.where(a >= 16)
    box = (int(xs.min()), int(ys.min()), int(xs.max()) + 1, int(ys.max()) + 1)
    # 保留少量内边距，裁掉边缘零散半透明噪点
    pad = 12
    box = (max(0, box[0] - pad), max(0, box[1] - pad),
           min(im.width, box[2] + pad), min(im.height, box[3] + pad))
    return im.crop(box)

def rounded_bg(size, radius_ratio=0.225):
    start = np.array([10, 18, 32], dtype=np.float32)   # #0A1220
    end = np.array([20, 51, 66], dtype=np.float32)     # #143342
    yy, xx = np.mgrid[0:size, 0:size].astype(np.float32)
    t = ((xx + yy) / (2.0 * (size - 1)))[..., None]
    rgb = (start * (1 - t) + end * t).clip(0, 255).astype(np.uint8)
    rgba = np.dstack([rgb, np.full((size, size), 255, dtype=np.uint8)])
    bg = Image.fromarray(rgba, 'RGBA')
    ss = 4
    mask = Image.new('L', (size * ss, size * ss), 0)
    ImageDraw.Draw(mask).rounded_rectangle(
        [0, 0, size * ss - 1, size * ss - 1], radius=int(size * radius_ratio * ss), fill=255)
    mask = mask.resize((size, size), Image.LANCZOS)
    bg.putalpha(mask)
    return bg

def resize_fit(emblem, width):
    h = max(1, round(emblem.height * width / emblem.width))
    return emblem.resize((width, h), Image.LANCZOS)

def legacy(size):
    bg = rounded_bg(size)
    emblem = resize_fit(EMBLEM, round(size * 0.60))
    x = (size - emblem.width) // 2
    y = (size - emblem.height) // 2
    bg.alpha_composite(emblem, (x, y))
    return bg

def foreground(size):
    canvas = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    # 自适应图标安全区：前景核心内容控制在 60/108 内
    emblem = resize_fit(EMBLEM, round(size * 60.0 / 108.0))
    x = (size - emblem.width) // 2
    y = (size - emblem.height) // 2
    canvas.alpha_composite(emblem, (x, y))
    return canvas

EMBLEM = load_crop()
print('emblem content', EMBLEM.size)

legacy(1024).save(os.path.join(ROOT, 'icon_1024.png'))
foreground(432).save(os.path.join(ROOT, 'icon_foreground_432.png'))

densities = {'mdpi': 1.0, 'hdpi': 1.5, 'xhdpi': 2.0, 'xxhdpi': 3.0, 'xxxhdpi': 4.0}
for name, k in densities.items():
    d = os.path.join(RES, 'mipmap-' + name)
    legacy(round(48 * k)).save(os.path.join(d, 'ic_launcher.png'))
    foreground(round(108 * k)).save(os.path.join(d, 'ic_launcher_fg.png'))
    print(name, 'legacy', round(48*k), 'fg', round(108*k))
