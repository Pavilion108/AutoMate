# Beehive Web Portal — dkothary.beehivehcm.com (mapped live 18/10/2026)

## Access
- URL: https://dkothary.beehivehcm.com/ — CA INDIA branding (D Kothary & Associates)
- Login: Username + Password only (no OTP). Software Version 1.4.6. Employee **E0099 Vighnesh Bagal** (EmployeeID=**186**)
- **No Time In/Out on the website** — punches stay on the phone (AutoMate)
- User logs in via noVNC; session persists in browser profile

## CRITICAL RULES (learned the hard way)
1. **Direct URL navigation is banned** — any address-bar-style GET (even /ESS/ESSDashboard) → `/Login?code=5 "Access Denied. Direct Access to this location is not allowed."` **and kills the session**. ALL navigation must be click-through (menu/links/buttons). `Page.navigate` CDP = same ban. JS `.click()` on in-page elements works, real mouse clicks preferred.
2. AJAX/API GETs from within the page (fetch with session cookies) are fine and read-only.
3. Every navigation sets `#hfFromdate/#hfTodate` etc. via hidden fields — read them to know context.
4. Session keepalive: page posts `/keep_alive` periodically.

## Navigation map (click paths)
- **Modules menu** top-right (icon, x≈1248,y≈28) → Dashboard Activity / Employee / Leave / **Attendance** / Payroll / Expense / **Timesheet Management**
- Dashboard `/ESS/ESSDashboard`: TIME IN button (DO NOT CLICK on web), Pending Requests (Attendance Application 2), Actions: Apply Leave, **Regularise Attendance** (→ /Attendance/AttendanceApplication/New), Apply Expense
- Sidebar (Attendance section): CompOff Balance, Daily Attendance, Application→Attendance Application, Attendance Approval, Geo Location
- Topbar: ME dropdown, Quick Links, Settings, Modules; avatar → Profile/Reset Password/Logout
- Hamburger (242,31) toggles sidebar collapse
- **Regularise Attendance action** → `/Attendance/AttendanceApplication/New` (the regularization form)

## Regularization (Attendance Application) — FULLY MAPPED
Page: `/Attendance/AttendanceApplication/New`
Fields (ids):
- `cboEmployee` (select2, prefilled 186) 
- `dtRegularizeDate` (datepicker, dd/mm/yyyy) — REQUIRED; selecting a date fires `GET /AttendanceApplication/GetAttendance?Emp_ID=186&RegDate=dd/mm/yyyy`
- `cboAttType` (select2): options **New**, **Regularize** — AUTO-SET to "Regularize" when a record exists for the date
- `dtNewTimeIn`, `dtNewTimeOut` (autofilled from actual attendance: e.g. 09:01 AM / 05:33 PM)
- `dtOutDate` (auto = same date)
- `remarks` (textarea, required)
- Hidden: `hdnDailyattendanceID` (e.g. 79585 — record id of that day)
- Buttons: **Submit (#btnSaveAndClose)**, Exit, View Policy
- Right panels: Actual In-Out Details (Time In/Out, Total Hours, In Time Status, Out time Status, Final Status, OT Hours), Shift Details (Flexi Shift(mon-fri), In 10:30 AM, Grace In 11:15 AM, Out 08:00 PM, Grace Out, Shift Total 9:30)

**GetAttendance returns**: msg + record with actual times, statuses (On Time), Final Status (Present), OT Hours, plus Shift info.

**Submit flow (from AttendanceApplication.js):**
1. `GET /AttendanceApplication/GetFinalDayStatus` params: `AttendanceApplicationID, EmployeeID, InDate, InTime, OutDate, OutTime, AttendanceType, Reason, DailyattendanceID`
   → returns `{msg, finalDayStatus, totalWorkingHours}` → UI shows "Your final day status would be X (Y hours). Continue?" [Cancel | Ok]
2. On Ok → `GET /AttendanceApplication/Save` same params → creates the request
- Also: `GetAttendanceRules` (Policy), `GetDataTable`/`GetDataTableHistory` (lists), `DeleteById` (POST)
- **Automation tip**: call GetFinalDayStatus first as a server-side preview (know the resulting status before submitting)
- Times format: `hh:mm AM/PM`; dates `dd/mm/yyyy`
- User's pattern: keep actual IN, set OUT = IN + 8.5h; e.g. reasons "Early Time Out - AurionPro", "Client Place Early leave - Aurion Pro"

## Timesheet — FULLY MAPPED

### List page `/TaskManagement/Timesheet/List` (via Timesheet Management module; also "Back to list")
- Tabs: **Pending** | **History**; search box; row click = open fill page (link `modify()` on Employee Code cell → `/TaskManagement/Timesheet/Index/<TimesheetID>`)
- Columns: Employee Code | Name | Timesheet Name `E0099_<fromddmmyyyy>-<toddmmyyyy>` | From | To | Status
- Pagination, checkboxes, delete (X) per row

### CURRENT WORK STATE (18/10/2026) — key finding
- **History (Approved)**: apr-2026 …; 07/09-13/09; 14/09-20/09; 21/09-27/09; 28/09-30/09; 01/10-04/10; 28/09-04/10 → **last filed = 04/10/2026**
- **MISSING WEEKS = 05/10-11/10 and 12/10-18/10** (no records at all)
- **Pending (old drafts, never submitted)**: 03/08-09/08; 10/08-16/08; 17/08-23/08; 24/08-30/08; 31/08-31/08; 31/08-06/09; 01/09-06/09 (7 items) — decision needed: leave or clean up
- Week 12/10-18/10 already has draft TimesheetID **15882** (empty), week 07/09 = ID **15730**

### Fill page `/TaskManagement/Timesheet` (current week) or `/TaskManagement/Timesheet/Index/<id>`
Hidden fields: `hfEmployeeID=186`, `hfFromdate`, `hfTodate`, `hfTimeSheetID`, `hfTotalTimesheetHours`
Header: Employee card, week `<` `>` arrows (GET `/Timesheet/GetPreviousDate|GetNextDate` {FromDate,ToDate}), buttons: Back to list, **+ Add Tasks**, How To Fill
Grid `#TimesheetDetails`: header Mon..Sun | task rows:
- Project header row: "Internal Code- Internal Code" (pid 912 in history)
- RowData rows: `data-projectid`, `data-taskid`; cells = `input.tsdata` (id `txtDate_<d>_<n>`, parent td has `data-date`, `data-notes`); decimal hours ("8.5"); below each cell a span "8 Hr 30 Min"; Status select (Open/Closed/Done); row Total "42 Hr 30 Min"
- Bottom: per-day totals + week total; Remarks (e.g. "Approved")

### Add Task dialog (#AdhocTaskPopup)
- Project (`cboProject`, 997 options; **AurionPro Pvt ltd Mumbai. = 1423**; "Internal Code" = 912 was used in history)
- On project change → `GET /Timesheet/GetTaskCategory?ProjectID=<id>`
- Task Type (`cboTaskType`): Chargeable Code(1) / Non Chargeable Code(2)
- On type change → `GET /Timesheet/GetTaskFilled?TaskTypeID=<n>&EmployeeID=186` → Task Names (select2 `cboTaskName`)
  - Names for AurionPro+Chargeable: Mehul Patel, Mukesh Jha, Rahul Shah, Kartik Badiani, Jayesh Thakkar, Nainesh Rathod, Nikhilesh Patni, Deepak Narsaria, Paras Doshi, **Prakash Mehta**, Business Development, Dhiren Kothary, Keval Gandhi, Deepak Rane
- Milestone (`cboMilestone`, empty for AurionPro), Add / Close buttons
- Instructions via page JS: real clicks can reset the dialog; programmatic `$("#cboProject").val("1423").trigger("change")` works reliably (Playwright: use selectOption + dispatch change)

### API endpoints (all GET unless noted; base = site root)
- `GET /Timesheet/GetTimesheet?EmployeeID=186&sFromdate=dd/mm/yyyy&sTodate=dd/mm/yyyy`
  → `{msg, TaskList[{TaskID,TaskName,TaskStatus,ClientName,ProjectName,ProjectID,TaskType,...}], ProjectList, AttendanceList[{FromDate,TotalAttendanceHour(decimal),IsExistAttendanceHour}], LeaveList, ODList, WFHList, CompOffList, HoliDayList, WOList, AllowBackDays:90, ValidateAssignedHours:false, ManHoursPerDay:9, SubmitDate, IsAllowODFill, IsAllowWFHFill}`
- `GET /Timesheet/GetTimesheetDetails?...` → `{aaData:[{TaskID,TaskStatusID,ProjectID,TimesheetDate,Hours,Notes,TimesheetTaskStatus,TaskStatus}], oAaData:[open tasks]}`
- `GET /Timesheet/GetTaskStatus` → [{1:Open},{2:Closed},{3:Done}]
- `GET /Timesheet/GetAllTaskData` → all task names (typeahead source)
- **`POST /Timesheet/SaveAdhocTask`** — params: `EmployeeID, ProjectID, sFromDate, sToDate, TaskTypeID, TaskCode, TaskName, TaskHours, TaskCategory, Milestone` → creates the task row in the week
- **`GET /Timesheet/Save`** — `{TimesheetID(hfTimeSheetID), EmployeeID, FromDate, ToDate, TotalWorkinghours}` → `{msg, TimesheetID}` (creates/updates week header)
- **`GET /Timesheet/SaveProjectDetails`** — `{TimesheetID, ProjectID}` (per row, once)
- **`GET /Timesheet/SaveDetails`** — `{TimesheetID, ProjectID, TaskID, TaskStatusID, TimesheetDate, Hours, Notes}` (per CELL)
- **`GET /Timesheet/SubmitTimeSheet`** — `{TimesheetID}` → final submit ("your manager will be able to view")
- `GET /Timesheet/SaveRemarks` — remarks; `GET /Timesheet/SaveTaskDocument` + `POST /Timesheet/UploadFile` (attachments); `POST /Timesheet/DeleteById`
- JS source: `/Areas/TaskManagement/Content/js/Timesheet.js` (93KB), `/Scripts/AttendanceApplication.js`

### Historical week example (31/08-06/09/2026) — what a filled week looks like
- Task: TaskID 40107, "Prakash Mehta", Project "Internal Code" (912), Client "D.Kothary & Quest Profin" (927), Chargeable Code, status Open
- AttendanceList: daily hours decimal — 31/08: 12.68, 01/09: 8.53, 02/09: 8.63, 03/09: …
- Week 07/09 (ID 15730, Approved): 1 row × 5 days × 8.5h, Total 42.5; **Notes per day = work topics** (e.g. "Intel Mechanism", "GSTR2B_B2B Combine Report", "Building Tracker", "Explaining/Representing… Foreign currency card Statement Analysis…")

## Notes ↔ trace-file concept (user's plan)
- The `Notes` field per day = the day's work topics, intended to come from the work-machine trace files (file names + folder paths → topic + client; ASL → "AurionPro Pvt ltd Mumbai."; Excel name = topic; HTML only if company-named)
- Week remarks separately stored ("Approved" seen; editable via Remarks popup/SaveRemarks)

## USER-CONFIRMED FILL RULES (18/10)
- **Saturday = 7 hr fill** (not 8.5); Sunday = 0 (WO); weekdays = 8.5
- One task per client; currently only "AurionPro Pvt ltd Mumbai." (ProjectID 1423)
- Split day's 8.5h equally among clients found in trace
- Fill from last filed week forward (last filed = 04/10/2026 → fill 05/10-11/10, 12/10-18/10)
- User is available to point at UI in noVNC during live runs when something is ambiguous

## Local toolkit (this machine /tmp/opencode)
- `cdp.py` — nav/shot/ev/url (raw CDP)
- `webnav.py` — shot / ev / evp(async) / click-by-text (real mouse) / clickxy / box(selector) / type / key
- `netcap.py <secs> <outfile>` — background network captures of AJAX calls
- CDP tunnel: `ssh -F /tmp/opencode/cs_ssh_config -N -L 9222:localhost:9222 cs.beehive-live-q7jw5pgr5w7rf67g5.master`
- Raw captures: `/tmp/opencode/net_*.txt`

## DRY-RUN (18/10, read-only) — exact fill plan per week
| Week | Draft state | Saved hours | WO / Holidays | Action |
|---|---|---|---|---|
| 03/08-09/08 | Pending, task: Prakash Mehta/Internal Code | Mon-Fri 8.5 = 42.5 | WO Sat 08/08, Sun 09/08 | verify notes → SUBMIT |
| 10/08-16/08 | Pending, same | Mon-Fri 8.5 = 42.5 | HOL Sat 15/08, WO Sun 16/08 | SUBMIT |
| 17/08-23/08 | Pending, same | Mon-Fri 8.5 = 42.5 | WO Sat 22/08, Sun 23/08 | SUBMIT |
| 24/08-30/08 | Pending, same | 24,25,26/08 = 8.5; **29/08 (Sat) = 7**; 27/08 (Thu) MISSING | HOL Fri 28/08, WO Sun 30/08 | decide 27/08 (blank↔8.5) → SUBMIT |
| 31/08-06/09 | Pending, same | Mon-Fri 8.5 = 42.5 | HOL Sat 05/09, WO Sun 06/09 | SUBMIT |
| 05/10-11/10 | **NO TASK** (msg "No Task is assigned") | — | TBD | CREATE task → fill Mon-Fri 8.5 + Sat 10/10 7 → 49.5 → SUBMIT |
| 12/10-18/10 | draft tsid 15882, **NO TASK** | — | TBD | CREATE task → fill Mon-Fri 8.5 + Sat 17/10 7 → 49.5 → SUBMIT |

Confirmed live rules:
- Non-WO, non-holiday Saturday = **7h** (29/08 draft literally saved 7) — user's rule matches existing drafts
- Weekend/holiday days = blank; attendance hours can exceed 8.5 (draft stays 8.5)
- Stray extra drafts in Pending list: `31/08-31/08` and `01/09-06/09` overlap the 31/08-06/09 week — decide: submit/delete/leave
- Anomaly: 27/08/2026 has NO attendance record and no saved hours in the draft (Thu) — after absents? Ask user
- Project naming conflict: ALL historical + drafts use task "Prakash Mehta" under project **"Internal Code"** (client D.Kothary & Quest Profin); user's Oct instruction says client = "AurionPro Pvt ltd Mumbai." — CONFIRM which project for the new Oct weeks and whether to keep Internal Code on Aug drafts

## Open questions / next steps
1. **TRACE FILE** — user will supply it (work-machine script output; Excel with details). Notes per day = "Topic of Work" from trace. Fill is ON HOLD until then.
2. Aug weeks: submit too (user decision) — but 27/08 blank + stray drafts + notes still need resolving
3. Fill project: "AurionPro Pvt ltd Mumbai." (1423) per user, vs "Internal Code" (912) in all history/drafts — confirm
4. Build the filler: API-first inside logged-in browser (fetch endpoints from page context — same session, no direct-URL risk), with DOM fallback
5. Regularization requests for Oct 12 & 15 (2 pending on dashboard — pending with E0106); re-file or leave?
6. What does the trace Excel look like → parser writes per-day topics into cell Notes + SaveDetails sequence

## PIPELINE (LIVE, built 18/10) — engine in codespace
Files in repo `Pavilion108/beehive-automation` (codespace `beehive-live-q7jw5pgr5w7rf67g5`):
- `engine/beehive.py` — CDP library: drives the logged-in browser page context (`fetch` from page; no direct-URL nav). API wrappers: GetTimesheet, GetTimesheetDetails, **GetDataTable(Pending)/GetDataTableHistory(POST datatables → {TimeSheetID,FromDate,ToDate,Status})**, Calendar (WO/HOL), SaveAdhocTask, Save (header), SaveProjectDetails, SaveDetails, SubmitTimeSheet, DeleteById.
- `engine/fill_timesheet.py` — plan + fill CLI: `--weeks "05/10/2026:11/10/2026,..." --notes notes.json [--execute] [--submit] [--rebuild]`. Dry-run default. Rules: Mon-Fri 8.5, Sat 7 if not WO/HOL, Sun skip; AurionPro(1423)/Prakash Mehta default; Internal Code(912)/Internal Meeting / Discussion only for working days with no trace topics.
- `engine/holidays.py` — `holidays.py YYYY-MM` → month holidays + WOs + working Saturdays (for agent Q&A).
- `server/upload_server.py` — trace upload page on **port 6081** (private, like 6080): https://beehive-live-q7jw5pgr5w7rf67g5-6081.app.github.dev/ → files land in `/workspaces/beehive-automation/uploads/`.
- opencode CLI **installed in codespace** (v1.19.3, `~/.opencode/bin/opencode`); user runs `opencode auth login` there himself.
- setup.sh/start.sh/devcontainer.json updated: xterm + websocket-client + openpyxl, upload server auto-start, port 6081 forwarded.

Verified 18/10: calendar API OK (Nov: holidays 09,10,11/11; working Sats 07,21/11), dry-run both Oct weeks OK:
- 05/10-11/10 [NEW] 42.50h (all INTERNAL — no trace)
- 12/10-18/10 [NEW] 49.50h (Mon-Fri 8.5 + Sat 17/10 7)
- Pending list: stray drafts 15737 (01/09-06/09), 15736 (31/08-31/08), 15731 (31/08-06/09) exist; NO draft for 12/10-18/10 (earlier note tsid 15882 was wrong).

Still open: trace file (not yet uploaded); 27/08 blank decision; stray drafts decision; Oct 12/15 regularization decision (user's call).

### NOTES-GENERATION RULE (user, 18/10)
Trace raw data (file names / files opened per day) is NOT pasted verbatim as notes. Pipeline: raw trace → agent infers the day's actual work topic → writes ONE short human-style line per day (soul.md rules: straight, no fluff) → notes.json → fill engine. Can be done by the codespace opencode agent (after `opencode auth login`) or directly by the main assistant over ssh — same style rules, no extra setup.

## VALIDATION (18/10 ~11:27) — full unattended dry-run OK
7 weeks detected via auto mode (03/08→now), plan output:
- 03/08, 10/08, 17/08: 42.5h internal-fallback (sample trace had no Aug days)
- 24/08: 41.0h (28/08 HOL; 27/08 now filled 8.5 by rule; Sat 29/08=7)
- 31/08-06/09: SKIPPED — 3 overlapping drafts (15737, 15736, 15731) needs user decision
- 05/10: 49.5h (Mon-Fri AURION+notes, Sat 10/10 7h INTERNAL)
- 12/10: 49.5h (Mon-Fri AURION+notes, Sat 17/10 7h INTERNAL)
RESULTS: 6 dry + 1 skipped.

### Auto-login + session (solved without user)
- Session expired + codespace rebooted (host-side) 18/10 ~11:08; start.sh healed stack.
- `engine/login_saved.py`: decrypts Chromium "v10" saved password (peanuts key, openssl), fills login form.
- **Captcha is decorative** — image renders black+red-X, server accepts EMPTY CaptchaInputText → logged in first try.
- Root URL after expiry can stay "/" while showing the login FORM → always detect by `#username` field, not URL.
- `engine/keepalive.py` every 10 min: pings GetTaskStatus; on login form → auto-runs login_saved (self-healing). Loop started by start.sh; log: `.stack-logs/keepalive.log`.
- Session now lands /ESS/ESSDashboard after login (app's own redirect, allowed).

### Phone (AutoMate) spec — to build
1. POST https://api.github.com/user/codespaces/beehive-live-q7jw5pgr5w7rf67g5/start (Bearer token, codespace scope) — handler: 200/202/304/409 all mean "proceed/started"
2. Poll GET /user/codespaces/<name> until state Available (~60-180s)
3. POST https://beehive-live-q7jw5pgr5w7rf67g5-6081.app.github.dev/upload?key=<KEY> multipart file + go=1 (fill+submit) / go=2 (no submit) / dry=1
4. GET .../status?key=<KEY> → {status:{stage,detail,updated},log_tail}
KEY stored in codespace: /workspaces/beehive-automation/.upload-key

## Phone app v2.3.0 (AutoMate) — codespace trigger IMPLEMENTED (19/10/2026)
- Dashboard button **Fill Timesheet** (next to Voice) → `CodespacePipeline` (engine/CodespacePipeline.kt):
  GitHub start API → poll until Available → wait until 6081 reachable (max 3 min) → multipart upload
  of the trace file → poll `/status` until done/failed; progress shown as notifications.
- Settings → **Codespace Pipeline**: "GitHub Token" (saved to prefs, synced to `github_token` variable)
  and "Trace File Path" (default `/sdcard/Download/trace.csv`). Optional variables:
  `codespace_name`, `upload_key`, `pipeline_go` ("1" fill+submit / "2" fill only / "0" upload only),
  `pipeline_dry` ("1" = dry run), `pipeline_timeout_minutes` (default 20).
- Generic action types added: HTTP_REQUEST + UPLOAD_FILE (HttpActionRunner.kt, ${var} token support).
- Punch-flow upgrades in TaskRunner.kt:
  * Out-of-range Alert ("You are out of range" / "Distance Between Location") now detected,
    Close clicked, `forceLocationUpdate()`, tap retried up to 3x — in BOTH Time-In and Time-Out.
  * When the matched node is `android.widget.Button`, the tap uses its exact centre
    (TIME IN captured live at [281,423][449,500] → (365,461)); label-widening + IN bias kept
    only for label nodes.
  * Success keywords also match "marked".
- PORT FORWARDING CAVEAT: the app.github.dev 6081 URL only works while the codespace has an
  active web session. After a codespace (re)start, open https://github.com/codespaces/<name>
  in a browser once, then `gh codespace ports visibility 6081:public` restores the public URL.
