"""SmartTV electronics box - parametric model (CadQuery 2). All sizes in mm.
Run:  pip install cadquery  &&  python smarttv_box.py [output_folder]
Origin = inner left/front corner of the box floor. X right, Y back, Z up.
Change the values in "MEASURED PARTS" to your caliper readings and run again."""
import sys, os
import cadquery as cq

# ---------- MEASURED PARTS (check with a caliper) ----------
METER_CUT = (58.0, 28.0)          # meter body measured 57 x 27 by the user + 1 mm
METER_FLANGE = (61.5, 33.5)
CLIP_W, CLIP_H, CLIP_D = 25.0, 20.5, 14.5   # 5-way lever connector: width (measured), wire direction, thickness (data sheet)
CLIP_W_MAX = 27.0                 # data sheet width of the same type; the holder takes 25 to 27
CLIP_PLAY_D = 0.8
PCB = (100.0, 70.0, 1.6)          # new board rev.F, positions from its front left corner
PCB_HOLES = [(4, 4), (96, 4), (4, 50), (96, 50)]
# cables leaving the box: name, x of the connector on the board, cable diameter (ESTIMATED)
CABLES = [("TV", 6.6, 4), ("LUMINA", 17.8, 4), ("PIR BED", 30.2, 5), ("COM+BME", 46.0, 6),
          ("LED DATA", 61.5, 5)]
# supply + GND of the LED strips (TV and BED run on 12 V, HB on 5 V and is fed at both ends): straight from the lever clips, one exit per strip, x in the box
LED_POWER = [("TV 12V", 78.5, 6), ("BED 12V", 90.7, 6), ("HB 5V 1", 102.9, 6), ("HB 5V 2", 113.4, 6)]
SPARE = (127.4, 14.0, 8.0)        # free opening in the back wall for future cables to the lever clips: x, width, height
CABLE_SHIFT = {"TV": 0.8}         # small sideways move of the exit, away from the corner screw
POWER = (119.5, 10.0)             # 12 V cable bundle in the front wall: x, diameter
CONV = (30.0, 50.0, 30.0)         # USB 5V converter, measured by the user
# ---------- BOX ----------
IX, IY, IZ = 144.0, 166.0, 52.0   # inside size
W, FL, LID = 2.5, 2.5, 2.5        # wall, floor, lid thickness
R = 5.0                           # outer corner radius
SCREW = 2.6                       # pilot for M3 screws cutting into plastic
BOSS = 8.0
UNO = (3.0, 10.0)                 # Uno R4 WiFi corner; USB faces the left wall
UNO_SIZE = (68.6, 53.4, 1.6)
UNO_HOLES = [(13.97, 2.54), (15.24, 50.8), (66.04, 7.62), (66.04, 35.56)]
STAND = 5.0                       # height of the PCB supports
UNO_Z = 8.0                       # height of the Arduino supports
RELIEF = 3.0                      # depth of the recesses for solder joints
# shallow recesses (x0, y0, x1, y1) from the Arduino corner, for the solder joints of the power jack and the USB
UNO_GROOVES = [(-2, 6.2, 12, 14), (-2, 32.5, 10, 45)]
PX, PY = 5.5, 82.0                # PCB front left corner
METER_C = (72.0, 83.0)            # meter centre in the lid
CONV_C = (93.5, 29.5)
TIE = (6.0, 3.0)                  # tunnel under each bridge, for cable ties up to 4.8 mm wide
TIE_POS = 19.5                    # distance of the two ties from the middle of the converter
BED, TIE_Z = 5.0, 0.4             # top of the bridges, lower end of the small ramps
CONV_PLAY, CONV_LIP = 0.5, (1.8, 3.0)   # play on each side; lip thickness, height above the bridges
PITCH, ARM, PAD = 33.0, 1.8, 14.0  # clip holders; PAD = height of the clips above the floor, room for the wires below
CLIPS_Y = 42.9                    # middle of the first clip holder; leaves room in front for the sensor
LABELS = ["+12V", "GND", "GND", "+5V"]
# INA219 current sensor: holder that is part of the box, joined to the front wall and the corner post. Takes modules from 22 x 20 to 26 x 22.3 mm (width x height); a small one has some play but stays in.
INA = (26.0, 22.3)
INA_SMALL = (22.0, 20.0)
INA_X, INA_Y, INA_T = (114.0, 143.6), 8.3, 2.4   # back plate: x range, back face, thickness
INA_Z = 10.5                      # lower edge of the module
INA_GAP = 2.5                     # room behind the module for solder joints
# wires Arduino -> PCB: open box floor under the Arduino, nothing else. The Arduino rests on solid supports around its 4 screw holes.
WG_X0, WG_P = 15.8, 3.5           # x of the first PCB terminal, spacing of the terminals
UNO_OPEN = [(20.5, 0, 62, 24.1), (20.9, 0, 65.7, 70), (20.9, 0, 68.4, 14.4), (20.9, 48.9, 69.2, 70),
            (7.9, 24, 65.7, 55), (61, 33.5, 80, 41.5)]   # x0, y0, x1, y1 in the box
TERMINALS = "A3 A1 D8 D4 SCL SDA D11 D10 D7 D5 D6 D9 A2 3V3 5V GND 12V".split()
WIRE_D = 1.6                      # wire with insulation, ESTIMATED
VENT = 2.5                        # width of the ventilation slots
CLIP_WIRE = 3.9                   # thick wire in the lever clips, with insulation, ESTIMATED
SLOT_Z = 35.0                     # bottom of the cable slots in the walls

def bx(x0, y0, z0, x1, y1, z1):
    return cq.Workplane("XY").box(x1-x0, y1-y0, z1-z0, centered=False).translate((x0, y0, z0))

def cyl(x, y, z0, z1, d):
    return cq.Workplane("XY").circle(d/2).extrude(z1-z0).translate((x, y, z0))

BAY_W = CLIP_W_MAX + 0.4
BAY_D = CLIP_D + CLIP_PLAY_D

def clip_bay(yc, xw, lo_end=False, hi_end=False):
    """One holder. The connector stands with its wire holes DOWN, back to the wall at x=xw, orange levers
    facing the middle of the box. It rests on a ledge at the wall and on two front corners; below it is open
    toward the middle, so it goes in from above with its wires already on. Two springy arms hook over its top."""
    y0, y1 = yc-BAY_W/2, yc+BAY_W/2
    s, h, xf = None, PAD+CLIP_H, xw-BAY_D-ARM
    add = lambda q: q if s is None else s.union(q)
    for y, sgn, end in ((y0, 1, lo_end), (y1, -1, hi_end)):
        c = lambda d: yc-sgn*d                                        # d = distance from the middle
        b = lambda x0, d0, z0, x1, d1, z1: bx(x0, min(c(d0), c(d1)), z0, x1, max(c(d0), c(d1)), z1)
        w = BAY_W/2
        out = w+ARM+1.0 if end else PITCH/2+0.05                      # neighbouring holders share one leg
        leg = b(xf, w, -0.5, xw, out, PAD)
        leg = leg.cut(cq.Workplane("XZ").polyline([(xw-3.5, -1), (xw-12.5, -1), (xw-12.5, 5.5), (xw-10, 8), (xw-6, 8), (xw-3.5, 5.5)]).close()
                      .extrude(90).translate((0, yc+45, 0)).intersect(b(xf, w-1, 0, xw, out+1, 9)))   # passage for wires along the wall
        s = add(leg)
        s = s.union(b(xw-11.5, w, PAD-0.1, xw-0.8, w+ARM, h+4.5))       # springy arm
        rib = [(c(w+0.1), h-7.5), (c(CLIP_W/2+0.1), h-5.5), (c(CLIP_W/2+0.1), h-2.5), (c(w+0.1), h-1.0)]
        hook = [(c(w+0.1), h-0.75), (c(CLIP_W/2-1.5), h+0.75), (c(CLIP_W/2-1.5), h+1.25), (c(w+0.1), h+4.5)]
        for p in (rib, hook):
            s = s.union(cq.Workplane("YZ").polyline(p).close().extrude(7.5).translate((xw-9.0, 0, 0)))
        s = s.union(b(xf, w, PAD-0.1, xw-12.2, out, PAD+18))            # front post
        s = s.union(b(xf, CLIP_W/2-0.8, PAD-0.1, xw-BAY_D, w+0.1, PAD+18))   # its lip, beside the levers
        q = [(c(w+0.1), PAD), (c(10.2), PAD), (c(10.2), PAD-1), (c(w+0.1), PAD-4.6)]
        s = s.union(cq.Workplane("YZ").polyline(q).close().extrude(xw-7.8-xf).translate((xf, 0, 0)))   # front corner rest
    q = [(xw+0.1, PAD), (xw-3, PAD), (xw-3, PAD-1), (xw+0.1, PAD-4.1)]
    return s.union(cq.Workplane("XZ").polyline(q).close().extrude(BAY_W+0.2).translate((0, y1+0.1, 0)))   # ledge at the wall

def clip_body(yc, xw, w=CLIP_W, h=CLIP_H, r=0.7):
    """Connector housing: flat back and wire side, large round on the lever side (drawn from photos)."""
    p = (cq.Workplane("XZ").moveTo(xw, PAD).lineTo(xw-CLIP_D+0.5, PAD).lineTo(xw-CLIP_D, PAD+4)
         .threePointArc((xw-CLIP_D+1.6, PAD+h-7), (xw-9.5, PAD+h)).lineTo(xw, PAD+h).close()
         .extrude(w).translate((0, yc+w/2, 0)))
    p = p.edges("|Y").edges(">X").fillet(r).faces("<Y or >Y").edges().chamfer(r*0.6) if r else p
    return p.mirror("XY", (0, 0, PAD+h/2))                             # wire side down

def ina_holder():
    """Back plate and two legs down to the floor. The module slides in from above, between
    the grips of the legs, and clicks under two springy tongues. Prints upright, no supports."""
    w, h = INA
    x0, x1 = INA_X
    y0, y1 = INA_Y, INA_Y+INA_T
    xc = (x0+x1)/2
    side = 1.8                                        # sides of the legs and front grips
    lip, deep = 2.6, 5.0                              # grip on the side edges; reach of the front grip, for narrow modules
    yb = y1+INA_GAP                                   # back of the module
    top = INA_Z+h-1                                   # top of the legs
    zt = INA_Z+h+0.2                                  # just above the module
    s = bx(x0, y0, -0.5, x1, y1, INA_Z+h+1.5)
    a, b = xc-w/2-0.2, xc+w/2+0.2
    for e, g in ((a, 1), (b, -1)):
        f = lambda p, q: (min(e+g*p, e+g*q), max(e+g*p, e+g*q))
        o, i = f(-side, 2.2)
        s = s.union(bx(o, y1-0.1, -0.5, i, yb, top))                       # leg behind the edge
        o, i = f(-side, deep)
        s = s.union(bx(o, y1-0.1, -0.5, i, yb, INA_Z+7.0))                 # wider below the tongue
        s = s.union(bx(o, y1-0.1, -0.5, i, yb+2.5, INA_Z))                 # bottom stop
        o, i = f(-side, 0)
        s = s.union(bx(o, y1-0.1, -0.5, i, yb+2.0+side, top))              # side of the leg
        y = yb+2.0                                    # room for the module; 1.8 mm thick, also across the slope
        p = [(e-g*side, y), (e+g*lip, y), (e+g*deep, y+deep-lip), (e+g*deep, y+deep-lip+side*1.414),
             (e+g*(lip-side*0.414), y+side), (e-g*side, y+side)]
        s = s.union(cq.Workplane("XY").polyline(p).close().extrude(top+0.5).translate((0, 0, -0.5)))   # front grip
        # tongue with a click bump above the upper edge of the module
        o, i = f(2.2, 5.7)
        o2, i2 = f(2.5, 5.4)
        s = s.cut(bx(o-0.1, y0-1, zt-15, i+0.1, y1+0.01, zt+4))
        s = s.union(bx(o2, y1-1.4, zt-15.5, i2, y1, zt+2.6))
        s = s.union(cq.Workplane("YZ").polyline([(y1-0.1, zt-2.6), (yb-0.1, zt), (yb+1.5, zt+0.3), (yb+1.5, zt+0.8), (y1-0.1, zt+2.6)])
                    .close().extrude(i2-o2).translate((o2, 0, 0)))
    s = s.union(bx(b+side-0.1, y0, -0.5, IX+0.1, yb+2.0+side, top))     # right leg goes up to the wall
    # joined to the front wall: left leg, middle rib; the corner post is on the right
    s = s.union(bx(CONV_C[0]+CONV[0]/2+4, -0.5, -0.5, x0+3.2, y0+0.1, INA_Z+h+1.5))
    s = s.union(bx(xc-1.5, -0.5, -0.5, xc+1.5, y0+0.1, INA_Z+h+1.5))
    return s.union(bx(IX-BOSS, 7.5, -0.5, x1, y0+0.1, INA_Z+h+1.5))

def ina_flex():
    """Free space behind the right tongue, taken from the corner post."""
    e = sum(INA_X)/2+INA[0]/2+0.2
    return bx(e-5.8, 6.9, INA_Z+INA[1]+0.2-15, e-2.1, INA_Y+INA_T-1.4, INA_Z+INA[1]+6)

def tie_y(yc):
    return [yc-TIE_POS, yc+TIE_POS]

def converter_mount(xc, yc):
    """Four bridges under the corners, no bed and no high walls. The converter rests on them; each
    cable tie runs under two of them and around the converter. Low lips keep it from sliding."""
    s, hx, hy = None, CONV[0]/2+CONV_PLAY, CONV[1]/2+CONV_PLAY
    t = TIE[0]/2
    for y, sy in zip(tie_y(yc), (-1, 1)):
        ye, yi = yc+sy*(hy+CONV_LIP[0]), y-sy*(t+2.5)            # outer and inner end of the bridge
        for sx in (-1, 1):
            f = lambda d: xc+sx*d
            b = lambda x0, y0, z0, x1, y1, z1: bx(min(x0, x1), min(y0, y1), z0, max(x0, x1), max(y0, y1), z1)
            xo, xi, top = f(hx+CONV_LIP[0]), f(hx-6), BED+CONV_LIP[1]
            q = b(xo, ye, -0.5, xi, yi, BED)
            q = q.cut(b(f(hx+9), y-t, 0, f(hx-9), y+t, TIE[1]))  # tunnel for the tie, on the box floor
            q = q.cut(b(f(hx+9), y-t, 0, f(hx), y+t, BED+9))     # the tie turns up beside the converter
            for ya, yb in ((ye, y+sy*t), (y-sy*t, yi)):
                q = q.union(b(f(hx), ya, 0, xo, yb, top))        # lips at the side
            q = q.union(b(xo, ye, 0, xi, yc+sy*hy, top))         # lip at the end
            s = q if s is None else s.union(q)
    return s

def bays_y():
    return [CLIPS_Y+i*PITCH for i in range(4)]

def boss_xy():
    b = BOSS/2
    return [(b, b), (IX-b, b), (b, IY-b), (IX-b, IY-b)]

def exits():
    """(name, x, diameter, side) of every cable slot in the walls."""
    e = [(n, PX+x+CABLE_SHIFT.get(n, 0), d, "back") for n, x, d in CABLES]
    e += [(n, x, d, "back") for n, x, d in LED_POWER]
    return e+[("12V", POWER[0], POWER[1], "front")]

def wgx(k):
    return WG_X0+WG_P*k

def vents():
    """Ventilation slots as boxes. Cool air comes in low at the front and left, warm air
    leaves through the lid above the converter and high in the right and back walls."""
    h, b = VENT/2, []
    for i in range(11):                                    # front wall, beside and in front of the converter
        x = 58.5+i*5
        b.append((x-h, -W-1, 6 if 82 < x < 105 else 15, x+h, 0.01, 45))
    for i in range(3):                                     # left wall, gap between Arduino and PCB
        b.append((-W-1, 67.5+i*5-h, 6, 0.01, 67.5+i*5+h, 45))
    for i in range(9):                                     # front wall above the Arduino
        b.append((13.5+i*5-h, -W-1, 24, 13.5+i*5+h, 0.01, 45))
    for y in [12.5+i*5 for i in range(11)]+[82.5+i*5 for i in range(15)]:   # left wall, above the boards
        b.append((-W-1, y-h, 26, 0.01, y+h, 45))
    for i in range(21):                                    # right wall, above the lever clips
        b.append((IX-0.01, 31+i*6-h, 34, IX+W+1, 31+i*6+h, 46))
    for i in range(5):                                     # back wall, under the last slots
        b.append((112.5+i*5-h, IY-0.01, 10, 112.5+i*5+h, IY+W+1, SLOT_Z-4))
    l = [(CONV_C[0]-17.5+i*5-h, ya, IZ-1, CONV_C[0]-17.5+i*5+h, yb, IZ+LID+1)
         for i in range(8) for ya, yb in ((7, 30.5), (34, 57.5))]
    return {"base": b, "lid": l}

def make_base():
    s = (cq.Workplane("XY").box(IX+2*W, IY+2*W, IZ+FL, centered=False)
         .translate((-W, -W, -FL)).edges("|Z").fillet(R).faces("<Z").edges().chamfer(0.6))
    s = s.cut(cq.Workplane("XY").box(IX, IY, IZ+1, centered=False).edges("|Z").fillet(R-W))
    for x, y in boss_xy():
        s = s.union(bx(x-BOSS/2, y-BOSS/2, -0.5, x+BOSS/2, y+BOSS/2, IZ)
                    .intersect(bx(-W, -W, -FL, IX+W, IY+W, IZ).edges("|Z").fillet(R)))
        s = s.cut(cyl(x, y, IZ-16, IZ+1, SCREW))
    # Arduino supports: solid around the 4 screw holes and under the USB side, open floor for the wires
    ux, uy0 = UNO
    blk = bx(ux-1, uy0-1, -0.5, ux+UNO_SIZE[0]+0.4, uy0+UNO_SIZE[1]+1, UNO_Z)
    if RELIEF:
        lim = bx(ux-1, uy0-1, -1, ux+UNO_SIZE[0]+0.4, uy0+UNO_SIZE[1]+1, 99)
        for gx0, gy0, gx1, gy1 in UNO_GROOVES:
            blk = blk.cut(bx(ux+gx0, uy0+gy0, UNO_Z-RELIEF, ux+gx1, uy0+gy1, UNO_Z+1).intersect(lim))
    for x0, y0, x1, y1 in UNO_OPEN:
        blk = blk.cut(bx(x0, y0, -1, x1, y1, UNO_Z+1))
    s = s.union(blk)
    for hx, hy in UNO_HOLES:                               # M3 screws cut directly into the plastic
        s = s.cut(cyl(ux+hx, uy0+hy, -1.3, UNO_Z+1, SCREW))
    # small ramps that turn the cable ties upward beside the block
    rx = ux+UNO_SIZE[0]+0.4
    xi = CONV_C[0]-(CONV[0]+3)/2-1.5
    for y in tie_y(CONV_C[1]):
        s = s.union(cq.Workplane("XZ").polyline([(rx-0.1, -0.5), (xi, -0.5), (xi, TIE_Z), (rx-0.1, 6)]).close()
                    .extrude(9).translate((0, y+4.5, 0)))
    # USB-C opening
    uy = UNO[1]+38.7
    s = s.cut(bx(-W-1, uy-8, UNO_Z+UNO_SIZE[2]+1.6-4.7, 1, uy+8, UNO_Z+UNO_SIZE[2]+1.6+4.8))
    # PCB: 4 screw posts, ledge under the plug edge (takes the push), short ledge at the front
    for hx, hy in PCB_HOLES:
        s = s.union(cyl(PX+hx, PY+hy, -0.5, STAND, 7.0)).cut(cyl(PX+hx, PY+hy, -0.8, STAND+1, SCREW))
    s = s.union(bx(PX, PY+PCB[1]-3.5, -0.5, PX+PCB[0], PY+PCB[1], STAND))
    s = s.union(bx(PX+15, PY, -0.5, PX+60, PY+3, STAND))
    s = s.union(converter_mount(CONV_C[0], CONV_C[1]))
    s = s.union(ina_holder()).cut(ina_flex())
    # clip holders + engraved names
    for i, (yc, t) in enumerate(zip(bays_y(), LABELS)):
        s = s.union(clip_bay(yc, IX, i == 0, i == 3))
        txt = (cq.Workplane("XY").text(t, 8, 1.6, combine=False)
               .rotate((0, 0, 0), (0, 0, 1), 90).translate((IX-BAY_D-ARM-6.5, yc, -0.8)))
        s = s.cut(txt)
    # one slot per cable, open at the top; the lid closes it
    for n, x, d, side in exits():
        ya, yb = (-W-1, 0.01) if side == "front" else (IY-0.01, IY+W+1)
        s = s.cut(bx(x-d/2-0.5, ya, SLOT_Z, x+d/2+0.5, yb, IZ+1))
    # name of the 12 V entry, engraved outside under its slot
    s = s.cut(cq.Workplane("XY").text("12V", 7, 1.5, combine=False).rotate((0, 0, 0), (1, 0, 0), 90)
              .translate((POWER[0], -W+0.8, SLOT_Z-8)))
    # spare opening, same shape as the cable slots
    s = s.cut(bx(SPARE[0]-SPARE[1]/2, IY-0.01, SLOT_Z, SPARE[0]+SPARE[1]/2, IY+W+1, IZ+1))
    for c in vents()["base"]:
        s = s.cut(bx(*c))
    return s

def make_lid():
    """Modelled in place on the box (z = IZ .. IZ+LID)."""
    s = (cq.Workplane("XY").box(IX+2*W, IY+2*W, LID, centered=False).translate((-W, -W, IZ))
         .edges("|Z").fillet(R).faces(">Z").edges().chamfer(0.8))
    g = 0.3
    t = 1.8                                            # rim that goes into the box
    ring = bx(g, g, IZ-3, IX-g, IY-g, IZ+0.1).cut(bx(g+t, g+t, IZ-4, IX-g-t, IY-g-t, IZ+1))
    for x, y in boss_xy():
        ring = ring.cut(bx(x-BOSS/2-0.4 if x > 20 else -1, y-BOSS/2-0.4 if y > 20 else -1, IZ-4,
                           x+BOSS/2+0.4 if x < 20 else IX+1, y+BOSS/2+0.4 if y < 20 else IY+1, IZ))
    s = s.union(ring)
    # tongues that close the slots above each cable
    for n, x, d, side in exits():
        ya, yb = (-W, 2.2) if side == "front" else (IY-2.2, IY+W)
        s = s.union(bx(x-d/2-0.2, ya, SLOT_Z+d+1, x+d/2+0.2, yb, IZ+0.1))
    for c in vents()["lid"]:
        s = s.cut(bx(*c))
    s = s.union(bx(SPARE[0]-SPARE[1]/2+0.3, IY-2.2, SLOT_Z+SPARE[2], SPARE[0]+SPARE[1]/2-0.3, IY+W, IZ+0.1))
    mx, my = METER_C
    s = s.cut(bx(mx-METER_CUT[0]/2, my-METER_CUT[1]/2, IZ-5, mx+METER_CUT[0]/2, my+METER_CUT[1]/2, IZ+LID+1))
    for x, y in boss_xy():
        s = s.cut(cyl(x, y, IZ-1, IZ+LID+1, 3.4))
        s = s.cut(cq.Workplane("XY").circle(1.7).workplane(offset=1.7).circle(3.3).loft()
                  .translate((x, y, IZ+LID-1.7)))
    return s

def make_test():
    """Small fit gauge: one clip holder and the meter opening."""
    clip = clip_bay(0, 0, True, True).union(bx(-22, -BAY_W/2-ARM-1, -1.5, 2, BAY_W/2+ARM+1, 0.01)).union(
        bx(0, -BAY_W/2-ARM-1, -0.1, 2, BAY_W/2+ARM+1, PAD+18))
    f = bx(-35, -20, 0, 35, 20, LID).cut(bx(-METER_CUT[0]/2, -METER_CUT[1]/2, -1, METER_CUT[0]/2, METER_CUT[1]/2, 9))
    conv = bx(-21.5, -31, -1.5, 21.5, 31, 0).union(converter_mount(0, 0))
    return clip, f, conv

def tube(pts, dia):
    """Straight wire segments with round joints, for the space check."""
    s = None
    for a, b in zip(pts, pts[1:]):
        v = cq.Vector(*b)-cq.Vector(*a)
        c = cq.Workplane(cq.Plane(origin=a, normal=v.toTuple())).circle(dia/2).extrude(v.Length)
        s = c if s is None else s.union(c)
        if b != pts[-1]:
            s = s.union(cq.Workplane("XY").sphere(dia/2).translate(b))
    return s

def board_wires():
    """Test routes of the 12 wires in use, only for checking space. SCL, SDA, D11, D10 and D7
    sit in front of their terminals and go straight over; the other 7 run under the Arduino:
    in along the floor, across, out above, down again at the back edge."""
    lo, mid, hi = 0.82, 2.45, 4.08
    zh, zt = UNO_Z+10.2, STAND+PCB[2]+3.2
    t = lambda k: wgx(TERMINALS.index(k))
    pin = {"SCL": 18.796, "SDA": 21.336, "D11": 34.036, "D10": 36.576, "D8": 41.656, "D7": 45.72, "D4": 53.34,
           "3V3": 35.56, "5V": 38.1, "GND": 40.64, "A1": 53.34, "A3": 58.42}
    pin = {k: UNO[0]+v for k, v in pin.items()}
    d = {}
    for k in ("SCL", "SDA", "D11", "D10", "D7"):
        d[k] = [(pin[k], 60.8, zh), (pin[k], 60.8, zh+2.8), (pin[k], 66.6, 17), (pin[k], 66.6, 7), (t(k), 77.5, 7),
                (t(k), 79.9, zt), (t(k), 86.8, zt)]
    # name, lane in, lane out, distance from the front wall (None = comes in from the back)
    run = [("GND", 9, 15, 6.8), ("5V", 7, 14, 5.0), ("3V3", 6, 13, 6.8), ("D8", 8, 4, None), ("D4", 12, 5, None),
           ("A1", 11, 3, 6.8), ("A3", 13, 2, 6.8)]
    for n, (k, i, o, yf) in enumerate(run):
        y, xe, xo = 51.5-1.75*(n % 2)-5.4*(n//2), wgx(i), wgx(o)
        if yf is None:
            p = [(pin[k], 60.8, zh), (pin[k], 60.8, zh+2.8), (xe, 65.5, zh), (xe, 65.5, lo)]
        else:
            p = [(pin[k], 12.5, zh), (pin[k], 12.5, zh+2.8), (pin[k], yf, zh+2.8), (xe, yf, zh+2.8), (xe, yf, lo)]
        p += [(xe, y, lo), (xe, y, mid), (xo, y, mid), (xo, y, hi), (xo, 54, hi), (xo, 57, lo)]
        if xo != t(k):
            p += [(xo, 66, lo), (t(k), 77, lo)]
        d[k] = p+[(t(k), 79.9, lo), (t(k), 79.9, zt), (t(k), 86.8, zt)]
    return {k: tube(p, WIRE_D) for k, p in d.items()}

WIRE_COL = {"A3": (.95, .8, .2), "A1": (1, .55, .1), "D8": (.5, .3, .1), "D4": (.55, .3, .75), "SCL": (.15, .4, .95),
            "SDA": (.95, .95, .95), "D11": (.15, .65, .85), "D10": (.17, .6, .3), "D7": (.9, .4, .6),
            "3V3": (.55, .2, .7), "5V": (.9, .15, .1), "GND": (.12, .12, .12)}

def dummies():
    """Simplified stand-ins of the electronics, only for checking space."""
    d = {}
    u = bx(UNO[0], UNO[1], UNO_Z, UNO[0]+UNO_SIZE[0], UNO[1]+UNO_SIZE[1], UNO_Z+1.6)
    for hx, hy in UNO_HOLES:
        u = u.cut(cyl(UNO[0]+hx, UNO[1]+hy, 0, 20, 3.2))
    z = UNO_Z+1.6
    u = u.union(bx(UNO[0], UNO[1]+34.2, z, UNO[0]+7.3, UNO[1]+43.2, z+3.2))
    u = u.union(bx(UNO[0]-1.8, UNO[1]+3.3, z, UNO[0]+11.6, UNO[1]+12.3, z+11))
    u = u.union(bx(UNO[0]+18, UNO[1]+49.5, z, UNO[0]+64, UNO[1]+52, z+8.5)).union(bx(UNO[0]+27, UNO[1]+1.3, z, UNO[0]+64, UNO[1]+3.8, z+8.5))
    d["uno_r4_wifi"] = (u, (0.05, 0.3, 0.55))
    f = os.path.join(os.path.dirname(os.path.abspath(__file__)), "SmartTV_PCB_revF.step")
    if os.path.exists(f):
        p = cq.importers.importStep(f).translate((PX, PY, STAND))
    else:
        p = bx(PX, PY, STAND, PX+PCB[0], PY+PCB[1], STAND+PCB[2])
    d["pcb"] = (p, (0.1, 0.35, 0.22))
    # mated plugs and cables, estimated sizes
    pl = None
    for n, x, dia, side in exits()[:-1]:
        q = bx(x-dia/2, IY-12, SLOT_Z+0.05, x+dia/2, IY+W+12, SLOT_Z+dia)
        if n in [c[0] for c in CABLES]:
            q = q.union(bx(x-3, PY+61, STAND+13, x+3, PY+67, STAND+21.6))
        pl = q if pl is None else pl.add(q)
    # power plug (body outside the board, estimated) and its four wires
    d["power_plug"] = (bx(PX+69.2, PY-12.5, STAND+1.7, PX+91.4, PY-0.4, STAND+17), (0.15, 0.5, 0.25))
    d["power_wires"] = (bx(PX+72, PY-21.8, 5.6, 121, PY-13.6, 13.8), (0.7, 0.12, 0.1))
    d["cables"] = (pl, (0.12, 0.12, 0.13))
    c = CONV_C
    d["usb_converter"] = (bx(c[0]-CONV[0]/2, c[1]-CONV[1]/2, BED, c[0]+CONV[0]/2, c[1]+CONV[1]/2, BED+CONV[2]), (0.05, 0.5, 0.35))
    for i, y in enumerate(tie_y(c[1])):
        zt = BED+CONV[2]+0.1
        h = CONV[0]/2+1.6
        loop = bx(c[0]-h-1.3, y-2.4, 1.5, c[0]+h+1.3, y+2.4, zt+1.3).cut(bx(c[0]-h, y-3, 2.8, c[0]+h, y+3, zt))
        d["cable_tie_%d" % (i+1)] = (loop.union(bx(c[0]-4, y-4, zt, c[0]+4, y+4, zt+5)), (0.95, 0.8, 0.1))
    for i, yc in enumerate(bays_y()):
        body = clip_body(yc, IX)
        for k in range(5):
            body = body.cut(cyl(IX-5.5, yc+(k-2)*4.7, PAD-1, PAD+11, 4))
        d["clip_%d" % (i+1)] = (body, (0.6, 0.62, 0.64))
        lv = cq.Workplane("XY")
        lv = None
        for k in range(5):
            l = bx(IX-CLIP_D-0.7, yc+(k-2)*4.7-1.6, PAD+CLIP_H-18, IX-CLIP_D, yc+(k-2)*4.7+1.6, PAD+CLIP_H-6)
            lv = l if lv is None else lv.union(l)
        d["levers_%d" % (i+1)] = (lv, (0.95, 0.5, 0.1))
    # current sensor (larger module) in its holder and its wires; sizes from shop pages, routes estimated
    w, h = INA
    xc, yb = sum(INA_X)/2, INA_Y+INA_T+INA_GAP
    d["ina219_module"] = (bx(xc-w/2, yb+0.1, INA_Z, xc+w/2, yb+1.7, INA_Z+h), (0.4, 0.2, 0.6))
    d["ina219_terminal"] = (bx(xc-5.1, yb+1.7, INA_Z+h-8.5, xc+5.1, yb+11.7, INA_Z+h-0.5), (0.1, 0.35, 0.75))
    zt = INA_Z+h-0.5
    red = tube([(119.5, -14, 41), (119.5, 6, 41), (xc-2.5, yb+6, 43), (xc-2.5, yb+6, zt+0.1)], 2.6)
    red = red.add(tube([(xc+2.5, yb+6, zt+0.1), (xc+2.5, yb+6, 40), (139, 22, 39), (139, 22, 4), (IX-5.5, 28, 3.5), (IX-5.5, bays_y()[0]-9.4, 5), (IX-5.5, bays_y()[0]-9.4, PAD+8)], 2.6))
    d["wires_12V_plus"] = (red, (0.85, 0.1, 0.1))
    thin = tube([(123.6, 17, 12), (123.6, 21, 6), (123.6, 30, 3), (123.6, 78, 3), (118, 81, 24), (111, 100, 24)], 3)
    d["wires_ina219_signal"] = (thin, (0.95, 0.8, 0.2))
    # thickest wires that fit the clips, bent out toward the middle (radius 10 mm), all places taken except the sensor's
    for i, yc in enumerate(bays_y()):
        f = None
        for k in range(5):
            if i == 0 and k == 0: continue
            y, r, x = yc+(k-2)*4.7, 10.0, IX-5.5
            path = (cq.Workplane("XZ", origin=(0, y, 0)).moveTo(x, PAD+8).lineTo(x, PAD)
                    .radiusArc((x-r, PAD-r), r).lineTo(126.2, PAD-r))
            q = cq.Workplane("XY", origin=(x, y, PAD+8)).circle(CLIP_WIRE/2).sweep(path)
            f = q if f is None else f.add(q)
        d["clip_wires_%d" % (i+1)] = (f, ((.85, .1, .1), (.12, .12, .12), (.12, .12, .12), (.95, .75, .1))[i])
    for k, w in board_wires().items():
        d["wire_"+k] = (w, WIRE_COL[k])
    mx, my = METER_C
    m = bx(mx-28.5, my-13.5, IZ+LID-11.5, mx+28.5, my+13.5, IZ+LID)
    m = m.union(bx(mx-METER_FLANGE[0]/2, my-METER_FLANGE[1]/2, IZ+LID, mx+METER_FLANGE[0]/2, my+METER_FLANGE[1]/2, IZ+LID+2))
    d["battery_meter"] = (m, (0.75, 0.76, 0.76))
    d["meter_screen"] = (bx(mx-20, my-9.7, IZ+LID+2, mx+16, my+9.8, IZ+LID+2.1), (0.95, 0.97, 1))
    return d

def main(out):
    base, lid = make_base(), make_lid()
    clip, frame, conv = make_test()
    lid_print = lid.rotate((0, 0, 0), (1, 0, 0), 180)
    lid_print = lid_print.translate((0, IY, IZ+LID))
    parts = {"01_box_base": base.translate((0, 0, FL)), "02_lid_battery_meter": lid_print,
             "TEST_clip_holder": clip.translate((0, 0, 1.5)), "TEST_meter_opening": frame,
             "TEST_converter_mount": conv.translate((0, 0, 1.5))}
    # all three tests together on one plate
    plate = cq.Workplane(obj=cq.Compound.makeCompound([
        parts["TEST_meter_opening"].translate((35, 20, 0)).val(),
        parts["TEST_converter_mount"].translate((21.5, 75, 0)).val(),
        parts["TEST_clip_holder"].translate((70, 63, 0)).val()]))
    parts["00_all_tests"] = plate
    folder = {"01_box_base": "Printare/1.Cutie", "02_lid_battery_meter": "Printare/2.Capac"}
    for n, p in parts.items():
        f = out+"/"+folder.get(n, "Printare/3.Teste")
        os.makedirs(f, exist_ok=True)
        cq.exporters.export(p, f"{f}/{n}.step")
        cq.exporters.export(p, f"{f}/{n}.stl", tolerance=0.05, angularTolerance=0.2)
    os.makedirs(out+"/Ansamblu", exist_ok=True)
    asm = cq.Assembly(name="SmartTV_box")
    asm.add(base, name="box_base", color=cq.Color(0.85, 0.86, 0.88))
    asm.add(lid, name="lid", color=cq.Color(0.2, 0.45, 0.75))
    dm = dummies()
    for n, (s, c) in dm.items():
        asm.add(s, name="REF_"+n, color=cq.Color(*c))
    asm.export(out+"/Ansamblu/00_full_assembly.step")
    return base, lid, dm, parts

if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "box_output")
