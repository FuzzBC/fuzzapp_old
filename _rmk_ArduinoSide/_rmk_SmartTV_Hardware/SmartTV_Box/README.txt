SMARTTV ELECTRONICS BOX, for PCB rev.F (100 x 70 mm, routed)
Outside 149 x 171 x 57 mm. Walls 2.5 mm.

FILES (each numbered folder in Printare is a separate print, STL and STEP inside)
Printare/1.Cutie   01_box_base, print 1
Printare/2.Capac   02_lid_battery_meter, print 1
Printare/3.Teste   00_all_tests has all 3 small tests on one plate; print this first
Ansamblu           00_full_assembly.step, everything in place; parts named REF_ are stand-ins, do not print them
smarttv_box.py               editable source, sizes at the top
SmartTV_PCB_revF.step   board used by the source for the fit check

PRT: open the .step in SolidWorks, Creo or NX, then save as part.

CHECK BEFORE PRINTING (mm)
PCB outline and holes        100 x 70, rev.F
Cable diameters, ESTIMATED   TV 4, LUMINA 4, PIR BED 5, COM+BME 6, LED DATA 5, LED strip power 6 each,
                             12V bundle 10
USB 5V converter             50 x 30 x 30            measured by the user
Battery meter opening        58 x 28                 body measured 57 x 27 by the user
Lever clip, 5 wires          25 x 20.5 x 14.5        width measured by the user, rest PCT-215 data sheet;
                                                     the holder takes 25 to 27 wide
INA219 module                about 25 x 21-22.3   worked out from the shop photo of LC-SNZ-INA219-BLU and similar boards;
                                                     the holder is part of the box and takes 22 x 20 to 25.5 x 22.3
Arduino Uno R4 WiFi          68.6 x 53.4             standard size, USB position from the photo

Thinner cables are fine. The thickest that go through the slots:
TV 5, LUMINA 5, PIR BED 6, COM+BME 7, LED DATA 6, LED strip power (TV+BED, HB twice) 7 each, 12V bundle 11.

WIRES UNDER THE ARDUINO
No grooves and no posts. The Arduino sits 8 mm above the floor on solid supports around its 4 screw holes; the floor
under it and between the boards is open for the wires. Keep them flat on the floor, away from the solder joints.
Under the Arduino: A1, A3, 3V3, 5V, GND (in from the front edge), D4 and D8 (in from the back edge).
SCL, SDA, D11, D10 and D7 sit in front of their terminals and go straight to the PCB.

VENTILATION
2.5 mm slots in all four walls and in the lid above the 5V converter. For a box lying flat, lid up.
Do not put anything on the lid slots and leave about 2 cm free around the walls.

PRINT
PLA, 0.2 mm layers, 3 walls, no supports, 100% infill for everything.
The files are already turned the right way.

SCREWS
Lid: 4 x M3 x 12 countersunk. PCB: 4 x M3 x 6, not longer (2.6 mm holes, 5.8 mm deep, screws cut directly into the plastic).
Arduino: 4 x M3 x 8 (M3 x 10 fits too). The 4 holes are in the box: 2.6 mm wide, 9.3 mm deep, screws cut directly into the plastic.
Next to the SCL pin there is little room: use a screw head of at most 4.5 mm there, or leave that screw out.

CABLE TIES
Only 2, for the 5V converter (max 4.8 mm wide). The cables are not tied, so do not pull on them.

ASSEMBLY (power off)
1. Lever clips into their holders, wire holes DOWN, orange levers toward the middle. Fix the wires in the clip first and pull
   on each one to check it, then bend them toward the middle and press the clip down from above until both side arms click over the top.
   The clips sit 14 mm above the floor. The channel below is open toward the middle and also runs along the wall, from clip to clip,
   for the link between the two GND clips and the wire from the sensor. Wires up to 3.9 mm thick (over the insulation) fit in the model.
   Leave the wires a few centimetres longer: they go down, turn, and then up to the exits.
   To take a clip out, spread the two arms by hand.
   Sensor: slide the INA219 from above into its holder in the corner, in front of the +12V clip, until both tongues click,
   screw terminal up and toward the middle of the box. To take it out, push the two tongues toward the wall.
2. 5V converter: pass each of the 2 cable ties under two bridges, set the converter on the 4 bridges between the low lips,
   close the ties on top.
3. Lay the wires on the open floor, then the Arduino on its supports, USB toward the left wall, 4 screws.
   Order of the PCB terminals from the left wall: A3 A1 D8 D4 SCL SDA D11 D10 D7 D5 D6 D9 A2 3V3 5V GND 12V.
4. PCB on its 4 posts, plugs toward the back wall. The ledge under that edge supports it when you push plugs in.
5. Lay each cable in its slot in the back wall and plug it in. Leave a small loop inside.
   LED strip supply goes straight from the lever clips to the back wall. Nothing is written on that wall. Seen from above,
   plugs side up, from the signal cables toward the clips: TV + BED (12V, one cable), free slot, HB start (5V), HB end (5V), spare opening.
   Mark the cables: 12V must never reach HB. The spare opening is 14 x 8 mm, for future cables to the clips.
   The 12V supply cable enters at the slot marked 12V in the front wall and goes to: plus to VIN+ of the sensor, VIN- to the +12V clip; minus to the GND clip.
   Sensor, 4 thin wires along the floor beside the clips: SCL and SDA to the FIR row of the PCB,
   VCC to the 3V3 row of the PCB (LIPIRE FIRE), GND to the second GND lever clip.
   Go by the names printed on the module. See SmartTV_INA219/INA219_conectare_revF.png.
   PCB power plug (12V, 5V, 3V, GND): four thick wires from the lever clips.
6. USB: plug in from outside, through the left wall.
7. Battery meter into the lid, lid on, 4 screws. The lid tongues close the slots above the cables.
