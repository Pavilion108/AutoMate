# Beehive punch card - measured layout (Redmi 10, 720x1650)

Captured live on 2026-10-21/22 from the real Beehive app (v2.9.4, package
`com.app.beehivehrms`) with the AutoMate accessibility service.

## Two different screens

1. **Home dashboard** (what the app shows after sign-in)

   ```
   TextView  [281,64][436,102]   'Dashboard'
   TextView  [193,161][483,199]  'Hi, Vighnesh Bagal !'
   TextView  [277,353][477,391]  '12:25:34 AM'      <- live clock
   Button    [281,423][449,500]  '\uf017 TIME IN'    <- THE PUNCH BUTTON
   TextView  [4,576][720,610]    '  Quick info.'
   ```

   The punch is a real `android.widget.Button` whose text carries an icon
   prefix (`\uf017`). Its exact centre is the tap target: **(365, 461)**.
   A text search for "TIME IN" must therefore be a *contains* match, not an
   exact match, and a Button must be preferred over a caption node.

2. **Attendance screen** (reached via the "Attendance" menu entry)

   ```
   TextView  [96,399][365,429]   '09:39 AM'   <- recorded IN clock
   TextView  [96,429][365,449]   'IN TIME'    <- caption
   TextView  [365,399][634,429]  '08:05 PM'   <- recorded OUT clock
   TextView  [365,429][634,449]  'OUT TIME'   <- caption
   ```

   Two equal columns, 269 px wide each. The recorded clock sits directly
   above its caption. The historical working point for IN is the caption
   centre + 104 px in the clock's row = **(334, 424)**; the mirrored point
   in the OUT column is **(603, 424)**.

## Rules the automation follows

- The home dashboard greets with "Hi," and shows "Quick info" - neither
  identifies the attendance screen. The punch cards are identified by the
  captions "IN TIME" / "OUT TIME" (both present) or by the punch Button.
- After sign-in the app lands on the home menu, not on the attendance
  screen: the flow must open "Attendance" explicitly.
- A tap on the OUT column must never land on the IN column (that would book
  a time-in). Points inside the other column's caption are filtered out.
- Every tap is verified: the recorded clock of the card changing is the
  proof that the punch landed (the dashboard's live clock ticks every second,
  so the whole screen text is useless as a signal).
