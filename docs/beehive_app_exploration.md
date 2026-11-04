# Beehive HRMS app — exploration notes (Sun 18 Oct 2026, via ADB)

Package: `com.app.beehivehrms` (App Ver 2.9.4, NativeScript app, `com.tns.NativeScriptActivity`).
Employee: E0099 Vighnesh Bagal. Frequently shows LOGIN screen (session drops); E0099 + password prefilled, SIGN IN button center ~(359, 1029).

## Punch (TIME IN)
- Dashboard clock card: TIME IN = `android.widget.Button` text "TIME IN", bounds [281,423][449,500] → **center (365, 461)**.
- Attendance page (ME → Summary → Mark Attendance) has the same TIME IN + "YESTERDAY, <day> <date>" card (IN/OUT times) + CURRENT MONTH STATS tiles (MISSING / ON TIME / LEAVE / LATE IN / OUTDOOR / ABSENT, format "31 / N"; Oct: ABSENT 31/4).
- Dashboard ⓘ = clock-sync info note ("punch timings based on server time..."), CLOSE button ~(606, 947).

### Location error (out of office) — CAPTURED
- Alert dialog: "**Alert !**" — "Note: You are out of range Please move closer to the location to Mark Attendance." + "**Distance Between Location: 13.927 KM.**" + blue **Close** button (~(360, 1247)).
- No punch recorded when this fires.
- User's recovery: close → refresh GPS (airplane mode toggle) → optionally clear CACHE (NOT clear data) → retry.

## Attendance Calendar (ME → Attendance → Calendar)
Month grid; each worked day shows: IN time, OUT time, blue hours bar (e.g. 07:13), status bar:
- **Present** (green) = ≥ 08:30 hrs (e.g. 08:47, 08:33, 08:32)
- **Half Day P(...)** (green) = < 08:30 (e.g. 08:25, 07:54, 07:57)
- **Absent** (red) = no/bad attendance (Oct 8, 16; also 08:11-hrs day Oct 16 showed Absent)
- **WO** (pink) = week off (Sundays + some Saturdays: Oct 3 Sat = worked/Present, Oct 10 + 17 Sat = WO)
- Holiday names in red: Oct 2 "Gandhi Jayanti", Oct 19 "Dussehra"
- Tapping a day selects it; bottom bar shows "Selected Date : dd/mm/yyyy" + status (view only — no actions).

## Regularisation (ME → Attendance → Regularise = "Attendance Requests" page)
- Tabs PENDING / HISTORY + employee search.
- PENDING shows own requests: card = "Pending( Pending With (E0106 - Hemantkumar Rathod))" + E0099 + "Reason: Client Place Early leave - Aurion Pro" + In Time/Out Time lines; red ✕ = withdraw request.
  - Existing pending: 15/10/2026 09:21→05:51 PM, 12/10/2026 10:21→06:51 PM (both "Client Place Early leave - Aurion Pro").
- HISTORY: "Approved"/"Rejected" examples, reasons like "Early Time Out - AurionPro", "early time out - Client place - AurionPro", "Forgot to Time In - Working From Home" (rejected), "Early time Out - Aurion Pro". Times typically adjusted (Out later → full day). Pagination "Next >>".
- **CREATE action NOT found in app** (tried: calendar tap/long-press, requests page, summary tile, calendar selected-date bar). Likely raised via web portal — TO CONFIRM with user.

## Timesheet (ME → Timesheet)
- Weekly view: tabs "Goto List" | "Weekly Timesheet"; week nav "<" (189,196) ">" (525,196); label e.g. "Oct 12 - Oct 18, 2026"; Total Hrs; 7 clickable day rows (Mon 12 … Sun 18) at y≈411..957 (78px each), each "N Hours" — all 0 Hours for Oct 12-18 (unfiled).
- Tap a date row → day fill view: header "Oct 12 - Oct 18" + **Add Task** (top-right ~(588, 79)); day tabs Mon..Sun; "0 /9 Hours"; "Total : Hours".
- **Add New Task Entry** form: Project dropdown (381,178) / Task Type (324,282) / Task Name (322,376) / **Add Task** button [166,456][554,528].
  - Dropdown popups are NOT exposed to uiautomator (visual-only; must drive by screenshot/calibrated taps). Popup opens scrolled to current selection.
  - Project list: long client list incl. **"AurionPro Pvt ltd Mumbai."** (= ASL), also seen: LP Logistics, BOBCARD SGCO, LICHLF Trusteeship, Micro Units Development, Maruti Suzuki Arena (Velox Motors), etc.
  - Task Type: **Chargeable Code** / **Non Chargeable Code** (for the projects checked).
  - Task Name: manager names — Mehul Patel, Mukesh Jha, Rahul Shah, Kartik Badiani, Jayesh Thakkar, Nainesh Rathod, Nikhilesh Patni, Deepak Narsaria, Paras Doshi, **Prakash Mehta**, **Business Development**, Dhiren Kothary, Keval Gandhi, Deepak Rane (+more).
- **Goto List** → "Timesheet Application" page (PENDING/HISTORY tabs) = weekly SUBMISSIONS:
  - Pending backlog back to early Aug: E0099_01092026-06092026, _31082026-31082026, _24082026-30082026, _31082026-06092026, _17082026-23082026, _10082026-16082026, _03082026-... all "Pending".
  - Week detail (31/08–06/09): Total Hrs **42.5**; task line "**INTERNAL CODE / PRAKASH MEHTA :**"; Mon-Fri **8.5** each (5×8.5=42.5); Sat **HO** (holiday), Sun **WO**; Status:- Pending.
  - NOTE: no separate hours/description fields visible in the add-task form — hours entry step / INTERNAL CODE origin TO CONFIRM (did not save test entries to keep timesheet clean).

## Regularisation creation — FOUND (the + FAB)
- Dashboard, bottom-right **+ FAB** (clickable TextView node bounds [478,1208][717,1324], center ~(597,1266)) → opens orange menu: **Attendance Application** / **Expense Application** / **Leave Application**; FAB turns to blue ✕.
- **Attendance Application** form (menu item center (368,978)):
  - **REGULARIZE DATE** — native spinner date picker (day/month/year columns, CANCEL/OK)
  - After picking date, form shows: **ATTENDANCE TYPE** (default "New"), **NEW TIME IN** (default 10:30 AM), **NEW TIME OUT** (default 08:00 PM), **OUT DATE** (default = regularize date), **REASON**, **SUBMIT**
  - Back-press on form → "Press OK to exit !" confirm.
- History pattern: keep actual IN time, set NEW TIME OUT = IN + 8.5h (e.g. 09:21 AM → 05:51 PM; 10:21 AM → 06:51 PM), reason like "Client Place Early leave - <client>".

## Timesheet hours (user explanation)
- Add one task per client worked that day (currently only "AurionPro Pvt ltd Mumbai").
- Split the day's **8.5 hours equally** between the clients found for that day.
- Exact hours-entry step after "Add Task" still to be confirmed live.

## Filling strategy (user decision)
- Detect the last FILED week (check Timesheet Application for the most recent filed submission), then start filling from the week after it up to the current week.
- Trace file (from work machine, generated by a tracing script): file names + folder paths → topics (Excel/HTML names) and client identification (e.g. ASL → AurionPro Pvt ltd Mumbai). HTML files only count if named with a company name.

## Device
- Battery was 6%, not charging at end of session. ADB over mDNS: 192.168.0.185:40621 (port rotates).
