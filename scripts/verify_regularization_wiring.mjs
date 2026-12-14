#!/usr/bin/env node
import { readFileSync, existsSync } from "node:fs";
import { join } from "node:path";

const root = process.cwd();
const failures = [];

function read(rel) {
  const p = join(root, rel);
  if (!existsSync(p)) {
    failures.push(`${rel} does not exist`);
    return "";
  }
  return readFileSync(p, "utf8");
}

function must(rel, needles) {
  const src = read(rel);
  for (const needle of needles) {
    if (!src.includes(needle)) failures.push(`${rel} is missing: ${needle}`);
  }
  return src;
}

const client = must("app/src/main/java/com/automate/network/BeehiveMobileClient.kt", [
  "GetAttendanceFinalDayStatus",
  "SaveAttendanceApplication",
  "AttendanceType",
  "Regularize",
  "DailyattendanceID",
  "suspend fun getAttendance(",
  "suspend fun getFinalDayStatus(",
  "suspend fun saveAttendanceApplication(",
]);

must("app/src/main/java/com/automate/engine/RegularizationCalc.kt", [
  "SATURDAY_FULL_DAY_MINUTES = 7 * 60",
  "WEEKDAY_FULL_DAY_MINUTES = 8 * 60 + 30",
  "leave",
  " - ",
]);

must("app/src/main/java/com/automate/engine/RegularizationManager.kt", [
  "buildCandidates",
  "getRegularizationApplied",
  "markRegularizationApplied",
  "saveAttendanceApplication",
  "composeRemark",
]);

const taskRunner = must("app/src/main/java/com/automate/engine/TaskRunner.kt", [
  "promptForRegularization",
  "setPunchLocation",
  "CHANNEL_REGULARIZATION",
]);
const handlerStart = taskRunner.indexOf("fun handleMorningResponse(choice: MorningChoice)");
const handlerEnd = taskRunner.indexOf("suspend fun executeWorkFromHomeFlow", handlerStart);
if (handlerStart < 0 || handlerEnd < 0) {
  failures.push("TaskRunner.handleMorningResponse block not found");
} else if (!taskRunner.slice(handlerStart, handlerEnd).includes("promptForRegularization")) {
  failures.push("handleMorningResponse does not call promptForRegularization");
}

must("app/src/main/java/com/automate/engine/TriggerManager.kt", [
  "setPendingTimeInLocationName",
]);

must("app/src/main/java/com/automate/engine/VariableStore.kt", [
  "setPunchLocation",
  "getPunchLocationName",
  "markRegularizationApplied",
  "getRegularizationApplied",
]);

must("app/src/main/java/com/automate/MainActivity.kt", [
  "OPEN_REGULARIZATION",
  "Screen.Regularization",
]);

must("app/src/main/java/com/automate/ui/navigation/AppNavHost.kt", [
  "Regularization",
]);

must("app/src/main/java/com/automate/AutoMateApp.kt", [
  "CHANNEL_REGULARIZATION",
]);

must("app/src/main/java/com/automate/ui/regularization/RegularizationScreen.kt", [
  "Apply",
  "Regularization",
]);

must("app/src/main/java/com/automate/ui/regularization/RegularizationViewModel.kt", [
  "apply",
  "buildCandidates",
]);

if (!client.includes("<tem:AttendanceType>Regularize</tem:AttendanceType>")) {
  failures.push("BeehiveMobileClient does not send AttendanceType=Regularize");
}

if (failures.length > 0) {
  console.error("WIRING FAILED");
  for (const f of failures) console.error(" - " + f);
  process.exit(1);
}

console.log("WIRING OK");
