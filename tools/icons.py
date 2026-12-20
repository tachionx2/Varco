# Genera le icone di Varco (stato nella barra + icona dell'app).
import cairocffi as cairo, math, sys, os
out = sys.argv[1]; os.makedirs(out, exist_ok=True)
COL = {"on": (0.07,0.63,0.31), "off": (0.55,0.58,0.62), "paused": (0.85,0.6,0.0), "error": (0.85,0.19,0.15)}
def rr(c, x, y, w, h, r):
    c.new_sub_path(); c.arc(x+w-r,y+r,r,-math.pi/2,0); c.arc(x+w-r,y+h-r,r,0,math.pi/2)
    c.arc(x+r,y+h-r,r,math.pi/2,math.pi); c.arc(x+r,y+r,r,math.pi,1.5*math.pi); c.close_path()
def gate(c, s, col):
    # arco "varco": una porta ad arco stilizzata
    c.set_source_rgb(*col); rr(c, 0, 0, s, s, s*0.24); c.fill()
    c.set_source_rgb(1,1,1); lw = s*0.13; c.set_line_width(lw); c.set_line_cap(cairo.LINE_CAP_ROUND)
    cx, top, bot, r = s/2, s*0.30, s*0.76, s*0.22
    c.move_to(cx-r, bot); c.line_to(cx-r, top+r); c.arc(cx, top+r, r, math.pi, 2*math.pi); c.line_to(cx+r, bot); c.stroke()
for name, col in COL.items():
    for s in (16, 32):
        surf = cairo.ImageSurface(cairo.FORMAT_ARGB32, s, s); gate(cairo.Context(surf), s, col)
        surf.write_to_png(f"{out}/{name}-{s}.png")
for s in (48, 96, 128, 256, 512):
    surf = cairo.ImageSurface(cairo.FORMAT_ARGB32, s, s); c = cairo.Context(surf)
    g = cairo.LinearGradient(0,0,s,s); g.add_color_stop_rgb(0,0.12,0.44,0.92); g.add_color_stop_rgb(1,0.07,0.63,0.31)
    rr(c,0,0,s,s,s*0.24); c.set_source(g); c.fill()
    c.set_source_rgb(1,1,1); c.set_line_width(s*0.11); c.set_line_cap(cairo.LINE_CAP_ROUND)
    cx, top, bot, r = s/2, s*0.28, s*0.76, s*0.22
    c.move_to(cx-r, bot); c.line_to(cx-r, top+r); c.arc(cx, top+r, r, math.pi, 2*math.pi); c.line_to(cx+r, bot); c.stroke()
    surf.write_to_png(f"{out}/app-{s}.png")
print("ok")
