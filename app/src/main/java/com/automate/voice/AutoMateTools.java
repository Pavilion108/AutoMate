package com.automate.voice;

import com.google.ai.edge.litertlm.Tool;
import com.google.ai.edge.litertlm.ToolParam;
import com.google.ai.edge.litertlm.ToolSet;

import java.util.HashMap;
import java.util.Map;

import javax.inject.Inject;
import javax.inject.Singleton;

import kotlin.coroutines.Continuation;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.BuildersKt;

/**
 * Tools the local LLM can call. Thin Java wrappers over StatusBridge so that
 * litertlm's @Tool annotations never leak into this project's Kotlin sources
 * (its Kotlin metadata is newer than the compiler here can parse).
 */
@Singleton
public class AutoMateTools implements ToolSet {

    private final StatusBridge bridge;

    @Inject
    public AutoMateTools(StatusBridge bridge) {
        this.bridge = bridge;
    }

    @Tool(description = "Get AutoMate's current state: armed status, whether you already timed in today, exit-watch status, last known location, and saved office geofences.")
    @SuppressWarnings("unchecked")
    public Map<String, Object> getStatus() {
        return block(c -> bridge.getStatus((Continuation) c));
    }

    @Tool(description = "Arm AutoMate for today: turns on location monitoring and enables automatic check-in when the user arrives at the office.")
    @SuppressWarnings("unchecked")
    public Map<String, Object> armForToday() {
        return block(c -> bridge.armForToday((Continuation) c));
    }

    @Tool(description = "Disarm AutoMate for today: turns everything off until tomorrow morning. Use when the user is not going to the office.")
    @SuppressWarnings("unchecked")
    public Map<String, Object> disarmForToday(
            @ToolParam(description = "Short reason, e.g. 'not going to office'") String reason) {
        return block(c -> bridge.disarmForToday(reason, (Continuation) c));
    }

    @Tool(description = "Record a manual time-in: the user clocked into Beehive themselves. Schedules the checkout prompts from the real clock-in time.")
    @SuppressWarnings("unchecked")
    public Map<String, Object> recordManualTimeIn() {
        return block(c -> bridge.recordManualTimeIn((Continuation) c));
    }

    @Tool(description = "Record work from home: immediately marks Time-In and schedules automatic Time-Out (7 hours on Saturday, 8 hours 30 mins on other working days).")
    @SuppressWarnings("unchecked")
    public Map<String, Object> workFromHome() {
        return block(c -> bridge.workFromHome((Continuation) c));
    }

    @Tool(description = "Mark time-out now: performs the Beehive checkout.")
    @SuppressWarnings("unchecked")
    public Map<String, Object> timeOut() {
        return block(c -> bridge.timeOut((Continuation) c));
    }

    @Tool(description = "Book a Mumbai Metro ticket (Single or Return journey) via the browser-level cloud pipeline without opening WhatsApp on the phone.")
    public Map<String, Object> bookMetroTicket(
            @ToolParam(description = "Trip type: 'Single' for one-way, 'Return' for round-trip. Defaults to 'Single'.") String tripType) {
        String type = (tripType != null && !tripType.trim().isEmpty()) ? tripType.trim() : "Single";
        bridge.startMetroTicketFlow(type);
        Map<String, Object> out = new HashMap<>();
        out.put("ok", true);
        out.put("message", "Dispatched " + type + " metro ticket booking to browser pipeline.");
        return out;
    }

    @Tool(description = "Refresh the current GPS location and re-check it against saved office geofences.")
    @SuppressWarnings("unchecked")
    public Map<String, Object> refreshLocation() {
        return block(c -> bridge.refreshLocation((Continuation) c));
    }

    @Tool(description = "Save a new office location geofence so automatic check-in works there.")
    @SuppressWarnings("unchecked")
    public Map<String, Object> addOfficeLocation(
            @ToolParam(description = "Location name, e.g. 'DKC Office'") String name,
            @ToolParam(description = "Latitude in decimal degrees") double latitude,
            @ToolParam(description = "Longitude in decimal degrees") double longitude,
            @ToolParam(description = "Fence radius in meters, typically 150-300") float radiusMeters) {
        return block(c -> bridge.addOfficeLocation(name, latitude, longitude, radiusMeters, (Continuation) c));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T> T block(SuspendCallable<T> callable) {
        try {
            Object result = BuildersKt.runBlocking(
                    EmptyCoroutineContext.INSTANCE,
                    (scope, continuation) -> callable.call((Continuation) continuation)
            );
            return (T) result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Tool call interrupted", e);
        }
    }

    @Tool(description = "Launch another Android app by package name (e.g. 'com.google.android.gm', 'com.whatsapp').")
    @SuppressWarnings("unchecked")
    public Map<String, Object> launchApp(
            @ToolParam(description = "Package name to launch") String packageName) {
        return block(c -> bridge.launchApp(packageName, (Continuation) c));
    }

    @Tool(description = "Check if the current GPS location is inside the radius of a saved geofence.")
    @SuppressWarnings("unchecked")
    public Map<String, Object> isInsideGeofence(
            @ToolParam(description = "Geofence/location name to check") String name) {
        return block(c -> bridge.isInsideGeofence(name, (Continuation) c));
    }
    interface SuspendCallable<T> {
        Object call(Continuation<T> continuation);
    }
}
