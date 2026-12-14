# Beehive HRMS — Full Mobile API Blueprint

Captured 2026-12-06 from the live WSDL (`/tmp/bh.wsdl`, `/tmp/bh_xsd0..6.xsd`) and the official
NativeScript app bundle (`/tmp/bhapp/assets/app/`). **445 SOAP operations** total.

## Connection

- Endpoint: `https://dkothary.beehivehcm.com/MobileAPI/BeehiveMobileService.svc`
- Transport: SOAP 1.1, `Content-Type: text/xml; charset=utf-8`
- Header auth on every call:
  - `APIKey` = `eb1d5e90-e055-4110-b136-b0da97df9af4`
  - `APICode` = `ZGtvdGhhcnk=`
- Login: `ValidateLogin` / `ValidateLogin2` → `iduser` (this account: `176`, employee `E0099`)
- Response namespace is `a:`; always read `a:IsError` + `a:ErrorMsg` first.
- Full WSDL is the source of truth for any operation not detailed below.

## Attendance & regularization (the current task)

### Operations
| Operation | Direction | Purpose |
|---|---|---|
| `GetMarkAttendance` | read | Today's shift, `EnableTimeIn/Out`, current server date/time |
| `GetCalendarNew` / `GetCalendar` | read | Day statuses (`Present`, `Absent`, `Leave`, `WO`, `Holiday`, ...) |
| `GetAttendance` / `GetAttendanceData` / `GetAttendace` | read | One day's `DailyAttendanceID`, real In/Out, shift times, working hours |
| `GetAttendanceFinalDayStatus` | read | Preview the status a proposed regularization would produce |
| `GetFinalDayStatus` | read | Alternate preview operation (same idea) |
| `SaveAttendanceApplication` | write | Submit a regularization |
| `GetAttendanceApplication` | read | Existing applications |
| `GetEmployeeDeskAttendance` | read | History (`listType=History`) with `RegularizedIn/Out` |
| `GetRemarksList` | read | Remark presets — returns empty on this account; Reason is free text |
| `TimeIn` / `TimeOut` | write | Punch |
| `TimeInSelfie` / `TimeOutSelfie` | write | Punch with face image |
| `OfflineTimeIn` / `OfflineTimeOut` | write | Offline punch |
| `CheckIn` / `CheckOut` | write | Alternate punch pair |
| `GetShiftConfiguration` / `GetShiftDetail` | read | Shift rules |

### Live day flow
1. `GetMarkAttendance(userid)` → shift name, `ShiftInTime`, `ShiftOutTime`, `EnableTimeIn/Out`.
2. `GetCalendarNew(userid, start, end)` → `CalendarDataNew` items (`type`, `title`, `start`).
3. `GetAttendance(userid, date)` → `DailyAttendanceID` + real `InTime`/`OutTime` + `ShiftInTime`/`ShiftOutTime`.
4. `GetAttendanceFinalDayStatus(...)` → confirm the proposed times give `Present`.
5. `SaveAttendanceApplication(...)` → submit.

### `SaveAttendanceApplication` payload (order matters)
```xml
<tem:SaveAttendanceApplication>
  <tem:AttendanceApplicationID>0</tem:AttendanceApplicationID>
  <tem:userid>176</tem:userid>
  <tem:InDate>dd/MM/yyyy</tem:InDate>
  <tem:InTime>hh:mm AM</tem:InTime>
  <tem:OutDate>dd/MM/yyyy</tem:OutDate>
  <tem:OutTime>hh:mm AM</tem:OutTime>
  <tem:AttendanceType>Regularize</tem:AttendanceType>
  <tem:Reason>user remark - location</tem:Reason>
  <tem:DailyattendanceID>81662</tem:DailyattendanceID>
</tem:SaveAttendanceApplication>
```

### Rules verified live
- `AttendanceType` values: `New` (fresh attendance) and `Regularize`. Use `Regularize`.
- `Reason`: max **200 characters** (official app enforces it).
- Dates: `dd/MM/yyyy`. Times: `hh:mm AM` / `hh:mm PM` (no space also accepted).
- Full-day threshold: **weekday 8h30m**, **Saturday 7h00m**. `>=` → `Present`; below → `Half Day Absent`.
- Real Time In is kept; Time Out is extended. If the extension crosses midnight, `OutDate` = next day.
- 7-day window: older dates are rejected with
  `As per the configuration, you can't apply more than past 7 days.`
- There are **no latitude/longitude fields** in `SaveAttendanceApplication`; the location is carried in `Reason`.
- `GetRemarksList` returns `Count=0` for every `rtype` on this account.

### `GetAttendanceFinalDayStatus` request
`userid`, `AttendanceApplicationID=0`, `DailyattendanceID`, `InDate`, `InTime`, `OutDate`, `OutTime`, `AttendanceType`, `Reason`.
Response: `IsError`, `ErrorMsg`, `finalDayStatus`, `totalWorkingHours`.

### Key DTOs
`AttendanceDataDTO`: `DailyAttendanceID`, `FullDayStatus`, `InTime`, `OutTime`, `InTimeStatus`,
`OutTimeStatus`, `WorkingHours`, `ShiftName`, `ShiftInTime`, `ShiftOutTime`, `ShiftTotalHours`,
`ShiftGraceInTime`.

`AttendanceApplicationDTO` / `AttendanceApplicationData`: application id, dates/times, type,
reason, status, `DailyattendanceID`, `RegularizedIn`/`RegularizedOut`.

`MarkAttendanceDTO`: `CurrentDate`, `CurrentTime`, `EnableTimeIn`, `EnableTimeOut`, shift fields.

`CalendarDataNew`: `type` (`status`), `title`, `start` (ISO datetime), plus display/colour fields.

`EmployeeDeskAttendanceDTO`: `listType` values include `Pending`, `History`, `PendingView`,
`HistoryView`, `AdminPendingView`, `AdminHistoryView`, `PendingCancelled`, `HistoryCancelled`,
`AdminPendingCancelled`, `AdminHistoryCancelled`.

## What AutoMate uses now
- Punch: `TimeIn` / `TimeOut`
- Attendance: `GetMarkAttendance`, `GetCalendarNew`, `GetAttendance`, `GetAttendanceFinalDayStatus`, `SaveAttendanceApplication`
- Timesheet: `GetTimesheet`, `GetTimesheetDetails`, `SaveTimeSheet`, `SubmitTimeSheet`
- Not used yet: selfie punches, multi-punch, shift requests, WFH application, leave, travel, expense.

## Full operation inventory

Total operations: 445

## Attendance & Shifts (52)

`AdminApproveAttendanceApproval`, `AdminRejectAttendanceApproval`, `ApproveAttendanceApplication`, `ApproveMultipunchApplication`, `ApproveShiftRequest`, `CheckIn`, `CheckOut`, `DeleteMultiPunchApplication`, `GetAdminAttendanceApproval`, `GetAllShift`, `GetAttendace`, `GetAttendance`, `GetAttendanceApplication`, `GetAttendanceData`, `GetAttendanceFinalDayStatus`, `GetAttendancecompoffreq`, `GetCalendar`, `GetCalendarNew`, `GetDailyAttendanceStatusColor`, `GetEmployeeDeskAttendance`, `GetEmployeeDeskAttendanceAndroid`, `GetEmployeeDeskMultiPunch`, `GetEmployeeDeskShiftRequest`, `GetFinalDayStatus`, `GetManagerDeskAttendance`, `GetManagerDeskAttendanceAndroid`, `GetManagerDeskShiftRequest`, `GetMarkAttendance`, `GetMeAttendance`, `GetMultiPunch`, `GetMultiPunchApplicationDetail`, `GetMultiPunchFaceRegImage`, `GetMultipunchApplication`, `GetOTAttendanceList`, `GetOTEmpRemarks`, `GetOTRemarks`, `GetRemarksList`, `GetShiftConfiguration`, `GetShiftDetail`, `GetShiftRequestDetail`, `OfflineTimeIn`, `OfflineTimeOut`, `RejectAttendanceApplication`, `RejectMultipunchApplication`, `RejectShiftRequest`, `SaveAttendanceApplication`, `SaveMultiPunch`, `SaveShiftRequest`, `TimeIn`, `TimeInSelfie`, `TimeOut`, `TimeOutSelfie`

## Leave & Comp-off (64)

`AdminApproveCompoffApproval`, `AdminApproveCompoffRequestApproval`, `AdminApproveLeaveApproval`, `AdminApproveOptionalHoliday`, `AdminApproveShortLeaveApproval`, `AdminRejectCompOffApproval`, `AdminRejectCompoffRequestApproval`, `AdminRejectLeaveApproval`, `AdminRejectOptionalHoliday`, `AdminRejectShortLeaveApproval`, `ApproveCompoffApplication`, `ApproveCompoffRequestApplication`, `ApproveLeaveApplication`, `ApproveOptionalHoliday`, `ApproveShortLeaveApplication`, `CancelLeaveApplication`, `DeleteCompOffApplication`, `DeleteCompOffRequest`, `DeleteLeaveApplication`, `DeleteOptionalHolidayApplication`, `DeleteShortLeaveApplication`, `GetAdminCompoffApproval`, `GetAdminCompoffRequestApproval`, `GetAdminLeaveApproval`, `GetAdminOptionalHolidayApproval`, `GetAdminShortleaveApproval`, `GetCompOffApprovalDetail`, `GetCompoffApplicationdetail`, `GetCompoffBalance`, `GetCompoffBalanceList`, `GetEmployeeDeskCompoff`, `GetEmployeeDeskCompoffRequest`, `GetEmployeeDeskLeave`, `GetEmployeeDeskLeaveAndroid`, `GetEmployeeDeskOptionalHoliday`, `GetEmployeeDeskShortLeaveApplication`, `GetLeaveApplication`, `GetLeaveBalance`, `GetLeaveBalanceHistory`, `GetLeaveOpeningBalance`, `GetLeaveSubType`, `GetLeaveTypeRules`, `GetManagerDeskCompoff`, `GetManagerDeskCompoffRequest`, `GetManagerDeskLeave`, `GetManagerDeskLeaveAndroid`, `GetManagerDeskOptionalHoliday`, `GetManagerDeskShortLeave`, `GetMeLeave`, `GetOptionalHoliday`, `GetOptionalHolidayDetail`, `GetShortLeaveApplication`, `GetShortLeaveRule`, `RejectCompoffApplication`, `RejectCompoffRequestApplication`, `RejectLeaveApplication`, `RejectOptionalHoliday`, `RejectShortLeaveApplication`, `SaveCompoffApplication`, `SaveCompoffRequestApplication`, `SaveLeaveApplication`, `SaveOptionalHoliday`, `SaveShortLeaveApplication`, `SendBackLeaveApplication`

## WFH, Outdoor & Travel (49)

`AddVisit`, `AdminApproveOutdoorApproval`, `AdminApproveWFHApproval`, `AdminRejectOutdoorApproval`, `AdminRejectWFHApproval`, `ApproveOutdoorApplication`, `ApproveSpecialTravelApplication`, `ApproveTravelApplication`, `ApproveWorkFromHomeApplication`, `DeleteOutdoorRequest`, `DeleteTravelRequest`, `DeleteWorkFromHomeApplication`, `GetAdminOutdoorApproval`, `GetAdminWorkFromHomeApproval`, `GetClientVisit`, `GetClientVisit2`, `GetDomesticTravelRequestDetails`, `GetEmployeeDeskOutdoor`, `GetEmployeeDeskOutdoorAndroid`, `GetEmployeeDeskTravel`, `GetEmployeeDeskTravelAndroid`, `GetEmployeeDeskWorkFromHome`, `GetManagerDeskOutdoor`, `GetManagerDeskOutdoorAndroid`, `GetManagerDeskSpecialTravel`, `GetManagerDeskTravel`, `GetManagerDeskTravelAndroid`, `GetManagerDeskWorkFromHome`, `GetMeTravelExpense`, `GetMyTravelExpense`, `GetOutdoorApplication`, `GetOutdoorDetail`, `GetTravelCityName`, `GetTravelDefault`, `GetWFHTaskDetail`, `GetWorkFromHomeConfig`, `RejectOutdoorApplication`, `RejectSpecialTravelApplication`, `RejectTravelApplication`, `RejectWorkFromHomeApplication`, `SaveDomesticTravelRequest`, `SaveDomesticTravelRequestAndroid`, `SaveOutdoorApplication`, `SaveOutdoorApplicationJson`, `SaveWorkFromHomeApplication`, `SubmitDomesticTravelRequest`, `ValidateODDetail`, `ValidateWFHTask`, `VisitLogData`

## Timesheet (21)

`ApproveEmpWeeklyTimesheet`, `GeTimesheetConfigList`, `GetNextDateTimesheet`, `GetPreviousDateTimesheet`, `GetTimesheet`, `GetTimesheetApplication`, `GetTimesheetApprovalDetails`, `GetTimesheetApprovalList`, `GetTimesheetApprovalTaskDetails`, `GetTimesheetDetails`, `GetTimesheetDetailsNew`, `GetTimesheetList`, `GetTimesheetProjectData`, `GetTimesheetTaskCategoryData`, `GetTimesheetTaskMappingData`, `RejectEmpWeeklyTimesheet`, `SaveEmployeeTaskTimesheet`, `SaveTimeSheet`, `SaveTimesheetAdhocTask`, `SaveTimesheetDetails`, `SubmitTimeSheet`

## Expense, Loan & Payroll (57)

`ApproveExpenseRequest`, `ApproveExpenseRequestAboveLimit`, `ApproveExpenseRequestAndroid`, `ApproveExpenseRequestNew`, `ApproveLoanApplication`, `ApproveLocalExpenseRequestAndroid`, `DeleteExpenseDetail`, `DeleteExpenseRequest`, `DeleteLoanApplication`, `DeleteMilestone`, `GetAdvancePaymentDetail`, `GetAmountByHour`, `GetBankList`, `GetCTCStructure`, `GetCTCStructureDetail`, `GetCurrencyRate`, `GetEmiForEmiBasisLoan`, `GetEmiForLoan`, `GetEmiForPeriodBasisLoan`, `GetEmployeeDeskExpenseRequest`, `GetEmployeeDeskExpenseRequestAndroid`, `GetEmployeeDeskLoanApplication`, `GetEmployeeForm16List`, `GetEmployeeTaskReminder`, `GetExpenseConfiguration`, `GetExpenseDefault`, `GetExpenseDetailsData`, `GetExpenseMode`, `GetExpenseMonth`, `GetExpenseProject`, `GetExpenseRequestDetails`, `GetExpenseSubMode`, `GetLoanApplicationDetail`, `GetLoanDeductionList`, `GetLoanInterestRule`, `GetLoanTypeList`, `GetManagerDeskExpenseRequest`, `GetManagerDeskExpenseRequestAboveLimit`, `GetManagerDeskExpenseRequestAndroid`, `GetManagerDeskLoan`, `GetMaxAmtforloan`, `GetMePayroll`, `GetMeTax`, `GetSalarySlip`, `GetSalarySlipNew`, `RejectExpenseRequest`, `RejectExpenseRequestAboveLimit`, `RejectExpenseRequestAndroid`, `RejectLoanApplication`, `SaveAndUpdateLoanApplication`, `SaveEmployeeTaskReminder`, `SaveEmployeeTaskReminderNew`, `SaveExpenseRequest`, `SaveMilestone`, `SendBackExpenseRequest`, `StopEmployeeTaskReminder`, `SubmitExpenseRequest`

## Tasks, Projects & Performance (81)

`AddToThisWeekTask`, `ApproveKRAApproval`, `ApproveTaskApproval`, `DeleteKRADetails`, `DeleteToDoList`, `GetCollaboratorsEmployeeList`, `GetDashboard`, `GetDashboardMessageDetails`, `GetDashboardMessages`, `GetEditKRAEntryApplicationDetail`, `GetEditTaskDetail`, `GetEmpOnBoard`, `GetEmployeeAllTask`, `GetEmployeeDeskQuickLink`, `GetEmployeeSubTaskDetails`, `GetEmployeeTaskAttachments`, `GetEmployeeTaskAttachmentsNew`, `GetEmployeeTaskByProject`, `GetEmployeeTaskCollaborators`, `GetEmployeeTaskDetailsComments`, `GetEmployeeTaskDetailsList`, `GetEmployeeTaskDetailsListOnLoad`, `GetGrievanceDashboard`, `GetHRDashboard`, `GetKPIDetail`, `GetKRAApprovalList`, `GetKRAEntryApplicationList`, `GetKRAEntryDetail`, `GetManagerTaskDetail`, `GetManagerTaskList`, `GetMeTaskSummary`, `GetMilestone`, `GetMyBoard`, `GetOnHoldTasks`, `GetProjectAllData`, `GetProjectList`, `GetProjectResourceSummary`, `GetProjectSummary`, `GetProjectTask`, `GetProjectTeam`, `GetTaskApprovalEmployeeList`, `GetTaskCloseTime`, `GetTaskCommentList`, `GetTaskLibrary`, `GetTaskList`, `GetTaskListNew`, `GetTaskNameList`, `GetTaskNameListNew`, `GetTaskPriorityList`, `GetTaskStartTime`, `GetTaskTypesList`, `GetTaskWeekIdByUserId`, `GetThisWeekTask`, `GetToDoList`, `GetToDoListByID`, `GetWorkSpaceIdByUserId`, `GetWorkSpaces`, `MoveToTask`, `RejectKRAApproval`, `RejectTaskApproval`, `SaveBoard`, `SaveEmployeeSubTaskDetails`, `SaveEmployeeTaskAttachmentNew`, `SaveEmployeeTaskDetails`, `SaveEmployeeTaskDetailsNew`, `SaveKRADetails`, `SaveProject`, `SaveProjectDetails`, `SaveProjectTeam`, `SaveQuickLink`, `SaveTaskAttachments`, `SaveTaskComment`, `SaveTaskLibrary`, `SaveToDoData`, `SendBackTaskApproval`, `SubmitKraEntry`, `UpdateBoardStatus`, `UpdateEmployeeTaskDetails`, `UpdateEmployeeTaskDetailsNew`, `UpdateKPIDetails`, `UpdateKRADetails`

## HR, Admin & People (85)

`ApproveResignationApplication`, `DeleteEmployeeTagUser`, `ForgotPassword`, `GetATSInterviewQuestionansList`, `GetATSJobDataList`, `GetATSPipelineCandidateList`, `GetATSPipelineFilteredStageCount`, `GetAddress`, `GetAllEmployeeData`, `GetAllNotification`, `GetAssignToEmployeeList`, `GetAssignedGrievance`, `GetAssignedGrievanceDetail`, `GetBulletinDetail`, `GetBulletins`, `GetChartData`, `GetCircularDetail`, `GetCirculars`, `GetCityName`, `GetCityType`, `GetCompanyEvent`, `GetDirectory`, `GetEmployeeDailyFeedback`, `GetEmployeeDataForResignation`, `GetEmployeeDesk`, `GetEmployeeDeskGrievance`, `GetEmployeeDeskOvertime`, `GetEmployeeDeskResignation`, `GetEmployeeFollowedByMe`, `GetEmployeeHolidays`, `GetEmployeeTagUser`, `GetEventDetail`, `GetExitFeedbackFormQuestions`, `GetFormDetail`, `GetForms`, `GetGrievanceDetail`, `GetGrievanceSubType`, `GetGrievanceTrack`, `GetGrievanceType`, `GetHREmployeeExitFeedbackFormDetail`, `GetHREmployeeExitFeedbackFormList`, `GetInterviewFeedback`, `GetInterviewFeedbackDetail`, `GetManagerDesk`, `GetManagerDeskOvertime`, `GetMobileNotification`, `GetNotifications`, `GetOrgData`, `GetPolicies`, `GetPolicyAcceptanceData`, `GetPolicyDetail`, `GetPolicySignatureDetail`, `GetPollListData`, `GetPushnotificationtokenAsync`, `GetQuestionnairDetail`, `GetRMSInterviewDetail`, `GetRMSInterviewDetailOnSelect`, `GetRMSInterviewList`, `GetRMSInterviewRatingDetail`, `GetResignationApplication`, `GetResignationDetail`, `GetResignationStatusList`, `GetSurveyListData`, `GetSurveyPollAnswers`, `GetTodaysStatsAll`, `GetUnreadNotification`, `GetWishesList`, `NewGetPolicies`, `RejectResignationApplication`, `SaveAssignedGrievance`, `SaveEmployeeFeedback`, `SaveEmployeeTagUser`, `SaveExitFeedbackFrom`, `SaveGrievanceRequest`, `SaveHRExitFeedbackFrom`, `SaveInterviewFeedback`, `SaveRatingDetails`, `SaveResignationApplication`, `SendWishes`, `SendWishesAndroid`, `SubmitPolicySignature`, `SubmitPollData`, `SubmitRating`, `SubmitSurveyData`, `UpdateNotificationStatus`

## Auth, System & Location (16)

`DownloadFilePicker`, `GetAllData`, `GetGoogleApiKey`, `GetSSO`, `GetUserIdByEmpId`, `PinLocation`, `SendLoginOTP`, `SyncLocation`, `UploadFile`, `UploadFileAndroid`, `ValidateLogin`, `ValidateLogin2`, `ValidatePassword`, `ValidateSSoLogin`, `ValidateUserName`, `ValidateUserOTP`

## Other (20)

`ApproveOvertimeApplication`, `DeleteAtttendanceApplication`, `DeleteOverTimeApplication`, `GetCOreqApprovalDetail`, `GetClientList`, `GetDaysAndReasonList`, `GetMyTeamSummary`, `GetMyTeamSummaryList`, `GetOpeningDetail`, `GetOpenings`, `GetPreviousNextDate`, `GetPurposeList`, `GetReportingLevel`, `GetResourceSummary`, `GetRestrictionRules`, `GetTeamUser`, `RejectOvertimeApplication`, `SaveComments`, `SaveOTApplication`, `SaveOvertimeRequest`

## Notes / gotchas
- Both `GetAttendanceFinalDayStatus` and `GetFinalDayStatus` exist; the official app uses `GetAttendanceFinalDayStatus`.
- `GetAttendance`, `GetAttendanceData` and `GetAttendace` (typo) return the same DTO shape.
- Face punches are `TimeInSelfie`/`TimeOutSelfie`; multi-punch is `SaveMultiPunch` + `GetMultiPunch*`.
- Admin and manager desk variants exist for almost every employee-facing list.
- The official app's regularization screen is at
  `/tmp/bhapp/assets/app/app_attendance_attendance_module_ts.mjs` (function `doapplyattendance`).

## Write-path test (2026-12-07)

- `SaveAttendanceApplication` on `01/12/2026` (Present, `11:07 AM`–`07:41 PM`,
  `DailyAttendanceID=82856`) returned `IsError=false` with
  `AttendanceApplicationData i:nil="true"`. Success, but **no application ID is returned**;
  use `IsError` only.
- The created row was found by probing `GetAttendanceApplication(id)`: ID **18096**, reason
  `Test - pipeline check - Aurion Pro`. Deleted with
  `DeleteAtttendanceApplication(userid=176, attendanceid=18096)` → `IsError=false`;
  `GetAttendanceApplication(18096)` then returned no data.
- `GetEmployeeDeskAttendance` (every `listType`) did **not** show the fresh row, so it is not a
  reliable way to find a just-created application. `GetAttendanceApplication(id)` is.
- Duplicate guard: `SaveAttendanceApplication` on `30/11/2026` returned `IsError=true` with
  `Attendance application already exist between 30/11/2026 and 30/11/2026…`.
- 7-day window on 2026-12-07: `30/11` already applied, `01/12` Present, `05/12` Present,
  `02–04/12` Leave. **No Absent/Half Day exists to regularize right now.**
- AutoMate's filter currently matches the stated scope (Absent + Half Day). History shows the
  common real case is a **Present day with a missing/early Time Out** (e.g. `30/11/2026`:
  `InTime=10:59 AM`, no `OutTime`, calendar `Present`). The filter does not catch those yet.
