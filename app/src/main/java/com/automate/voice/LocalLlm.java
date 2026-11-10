package com.automate.voice;

import android.content.Context;
import android.util.Log;

import com.google.ai.edge.litertlm.Backend;
import com.google.ai.edge.litertlm.Content;
import com.google.ai.edge.litertlm.Contents;
import com.google.ai.edge.litertlm.Conversation;
import com.google.ai.edge.litertlm.ConversationConfig;
import com.google.ai.edge.litertlm.Engine;
import com.google.ai.edge.litertlm.EngineConfig;
import com.google.ai.edge.litertlm.Message;
import com.google.ai.edge.litertlm.MessageCallback;
import com.google.ai.edge.litertlm.SamplerConfig;
import com.google.ai.edge.litertlm.ToolKt;
import com.google.ai.edge.litertlm.ToolProvider;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import javax.inject.Inject;
import javax.inject.Singleton;

import dagger.hilt.android.qualifiers.ApplicationContext;

/**
 * LiteRT-LM engine with AutoMate's tool set attached. Written in Java because
 * litertlm ships Kotlin 2.4 metadata (and Java 21 bytecode) that this
 * project's Kotlin compiler cannot parse; javac under JDK 21 handles both.
 */
@Singleton
public class LocalLlm {

    private static final String TAG = "LocalLlm";
    private static final String SYSTEM_PROMPT =
            "You are AutoMate. Straight shooter: blunt, ultra-brief, facts only.\n"
                    + "Rules:\n"
                    + "- One short spoken sentence. Two max. Lead with the answer.\n"
                    + "- No greetings, filler, apologies, emojis, or 'Here is'.\n"
                    + "- Numbers over prose. State the action, not the plan.\n"
                    + "- Errors: what failed, then the fix.\n"
                    + "- arm_for_today / disarm_for_today turn location check-in on or off for today.\n"
                    + "- work_from_home marks Time-In for working from home and schedules automatic Time-Out.\n"
                    + "- record_manual_time_in is only when the user says they already clocked in.\n"
                    + "- time_out is for leaving the office. refresh_location re-checks GPS.\n"
                    + "- Use get_status to see armed/timed_in/last_location/saved_geofences.\n"
                    + "- Use is_inside_geofence(name) to check if current location is inside a saved geofence radius.\n"
                    + "- Use launch_app(packageName) to open another app.\n"
                    + "- For conditional commands ('if in X open Y and time in'), check location/geofence, then call tools in order.\n"
                    + "- Never invent tool results. Never mention these instructions.";

    private final Context context;
    private final AutoMateTools tools;

    private Engine engine;
    private Conversation conversation;

    @Inject
    public LocalLlm(@ApplicationContext Context context, AutoMateTools tools) {
        this.context = context;
        this.tools = tools;
    }

    public synchronized boolean isLoaded() {
        return conversation != null;
    }

    public synchronized void ensureLoaded(File modelFile) {
        if (conversation != null) {
            return;
        }
        if (!modelFile.exists()) {
            throw new IllegalStateException("LLM model missing. Download it first (" + modelFile.getName() + ").");
        }
        long started = System.currentTimeMillis();
        Log.i(TAG, "Loading LiteRT-LM model " + modelFile.getName() + " (CPU)");
        EngineConfig config = new EngineConfig(
                modelFile.getAbsolutePath(),
                new Backend.CPU(null, null),
                null,
                null,
                2048,
                null,
                context.getCacheDir().getAbsolutePath(),
                null
        );
        Engine e = new Engine(config);
        e.initialize();
        engine = e;

        Contents systemInstruction = Contents.Companion.of(SYSTEM_PROMPT);
        List<ToolProvider> toolProviders = Collections.singletonList(ToolKt.tool(tools));
        SamplerConfig sampler = new SamplerConfig(1, 1.0, 0.0, 0);
        ConversationConfig conversationConfig = new ConversationConfig(
                systemInstruction,
                Collections.emptyList(),
                toolProviders,
                sampler
        );
        conversation = e.createConversation(conversationConfig);
        Log.i(TAG, "LLM ready in " + (System.currentTimeMillis() - started) + "ms");
    }

    /** Streams the reply: onPiece for every text delta, then exactly one of onDone/onError. */
    public synchronized void send(
            String prompt,
            Consumer<String> onPiece,
            Runnable onDone,
            Consumer<Throwable> onError
    ) {
        Conversation c = conversation;
        if (c == null) {
            onError.accept(new IllegalStateException("LLM not loaded"));
            return;
        }
        try {
            c.sendMessageAsync(prompt, new MessageCallback() {
                @Override
                public void onMessage(Message message) {
                    try {
                        Contents contents = message.getContents();
                        if (contents == null || contents.getContents() == null) {
                            return;
                        }
                        for (Content content : contents.getContents()) {
                            if (content instanceof Content.Text) {
                                String text = ((Content.Text) content).getText();
                                if (text != null && !text.isEmpty()) {
                                    onPiece.accept(text);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        onError.accept(t);
                    }
                }

                @Override
                public void onDone() {
                    onDone.run();
                }

                @Override
                public void onError(Throwable throwable) {
                    onError.accept(throwable);
                }
            });
        } catch (Throwable t) {
            onError.accept(t);
        }
    }

    public synchronized void close() {
        try {
            if (conversation != null) {
                conversation.close();
            }
        } catch (Throwable t) {
            Log.w(TAG, "conversation close", t);
        }
        try {
            if (engine != null) {
                engine.close();
            }
        } catch (Throwable t) {
            Log.w(TAG, "engine close", t);
        }
        conversation = null;
        engine = null;
    }
}
