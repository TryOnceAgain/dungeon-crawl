#!/usr/bin/env python3
"""v4.60 图标生成器：像素骑士头盔（评审团五家投票 B 胜出，v4.52 拱门金菱被用户否）。
16x16 像素网格同源产出：legacy 五档方/圆 PNG、adaptive 前景位图（主体收进
安全圆）、商店 512、feature graphic 1024x500。背景层/monochrome 为矢量 XML。"""
import os
from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.join(os.path.dirname(__file__), "..")
RES = os.path.join(ROOT, "app/src/main/res")
STORE = os.path.join(ROOT, "store-assets")
BG = (20, 16, 30); BG2 = (26, 21, 40)
STEEL = (200, 206, 220); STEEL_D = (140, 148, 168)
RED = (216, 64, 72); TEAL = (64, 200, 190); GOLD = (245, 197, 66)
DARK = (30, 26, 44); SHOULDER = (52, 44, 78)

def cells():
    """返回 {(x,y): color} 16x16 像素图（骑士头盔+红缨+肩甲）。"""
    c = {}
    for (x, y) in [(7,1),(8,1),(6,2),(7,2),(8,2),(9,2),(5,3),(6,3)]:
        c[(x,y)] = RED
    for y, w in [(3,8),(4,10),(5,10)]:
        x0 = (16-w)//2
        for x in range(x0, x0+w):
            c[(x,y)] = STEEL if x < 8 else STEEL_D
    for y in range(6,11):
        for x in range(3,13):
            c[(x,y)] = STEEL if x < 8 else STEEL_D
    for x in range(4,12):
        c[(x,7)] = DARK
    c[(4,7)] = TEAL; c[(11,7)] = TEAL
    for x in range(1,6): c[(x,12)] = STEEL_D
    for x in range(10,15): c[(x,12)] = STEEL_D
    for x in range(2,14):
        c[(x,13)] = SHOULDER; c[(x,14)] = SHOULDER
    c[(7,13)] = GOLD; c[(8,13)] = GOLD
    return c

def draw_icon(size, round_crop=False, transparent=False, subject_scale=1.0):
    im = Image.new("RGBA", (size, size), (0,0,0,0) if transparent else BG+(255,))
    d = ImageDraw.Draw(im)
    if not transparent:
        u0 = size/16.0
        for r in range(16):
            for cc in range(16):
                if (r+cc) % 7 == 0:
                    d.rectangle([cc*u0, r*u0, (cc+1)*u0-1, (r+1)*u0-1], fill=BG2)
    # 主体：16 网格映射到 subject_scale 比例居中（adaptive 安全圆用 0.78）
    span = size * subject_scale
    off = (size - span) / 2
    u = span / 16.0
    for (x, y), col in cells().items():
        d.rectangle([off+x*u, off+y*u, off+(x+1)*u-1, off+(y+1)*u-1], fill=col+(255,))
    # 眼缝/呼吸孔细节（半格）
    d.rectangle([off+4*u, off+7*u, off+12*u-1, off+7.5*u-1], fill=DARK+(255,))
    d.rectangle([off+4*u, off+7*u, off+5*u-1, off+7.5*u-1], fill=TEAL+(255,))
    d.rectangle([off+11*u, off+7*u, off+12*u-1, off+7.5*u-1], fill=TEAL+(255,))
    for x in (6,7,8,9):
        d.rectangle([off+x*u+u*0.25, off+9*u+u*0.25, off+x*u+u*0.75-1, off+9*u+u*0.75-1],
                    fill=DARK+(255,))
    if round_crop:
        SS = 4
        mask = Image.new("L", (size*SS, size*SS), 0)
        ImageDraw.Draw(mask).ellipse([0,0,size*SS-1,size*SS-1], fill=255)
        mask = mask.resize((size,size), Image.LANCZOS)
        out = Image.new("RGBA", (size,size), (0,0,0,0))
        out.paste(im, (0,0), mask)
        return out
    return im

def feature_graphic():
    W, H = 1024, 500
    im = Image.new("RGB", (W,H), BG)
    d = ImageDraw.Draw(im)
    for r in range(0, H, 32):
        for cc in range(0, W, 32):
            if (r//32 + cc//32) % 7 == 0:
                d.rectangle([cc, r, cc+31, r+31], fill=BG2)
    icon = draw_icon(320).convert("RGB")
    im.paste(icon, (70, 90))
    font = "/usr/share/fonts/opentype/noto/NotoSerifCJK-Bold.ttc"
    f1 = ImageFont.truetype(font, 96); f2 = ImageFont.truetype(font, 33)
    d.text((440,150), "地牢探险", font=f1, fill=(240,234,220))
    d.text((444,280), "实时动作 · 程序化地牢 · 离线可玩", font=f2, fill=(178,166,205))
    return im

if __name__ == "__main__":
    for dpi, px in [("mdpi",48),("hdpi",72),("xhdpi",96),("xxhdpi",144),("xxxhdpi",192)]:
        folder = os.path.join(RES, f"mipmap-{dpi}")
        draw_icon(px).save(os.path.join(folder, "ic_launcher.png"))
        draw_icon(px, round_crop=True).save(os.path.join(folder, "ic_launcher_round.png"))
    # adaptive 前景位图：108dp*4=432，主体 0.78 收进安全圆，透明底
    fg = draw_icon(432, transparent=True, subject_scale=0.78)
    fg.save(os.path.join(RES, "drawable-nodpi", "ic_launcher_foreground.png"))
    os.makedirs(STORE, exist_ok=True)
    draw_icon(512).convert("RGB").save(os.path.join(STORE, "icon-512.png"))
    feature_graphic().save(os.path.join(STORE, "feature-graphic-1024x500.png"))
    # 三遮罩预览（方/圆/squircle 近似）
    prev = Image.new("RGB", (512*3, 512), (40,40,48))
    prev.paste(draw_icon(512).convert("RGB"), (0,0))
    prev.paste(draw_icon(512, round_crop=True).convert("RGB"), (512,0))
    prev.paste(draw_icon(512, subject_scale=0.86).convert("RGB"), (1024,0))
    prev.save(os.path.join(STORE, "preview-masks.png"))
    print("icons ok")
