/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.mobile.nativeapi;

import ai.kompile.cli.mobile.MobileHarnessEngine;
import org.graalvm.nativeimage.Isolate;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CTypeConversion;
import org.graalvm.word.WordFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Stable C ABI ({@code kmh_*}) for the stock-GraalVM AOT mobile Kompile CLI harness
 * ({@code libkompile_harness_android.so}).
 *
 * <p>Mirrors {@code GraphReasoningCApi}'s single-isolate, thread-affine lifecycle so Android
 * ({@code :kompile_harness} bound service via JNI) and iOS (Swift bridging header) can drive the
 * full Kompile harness without reverse C-to-Java function-pointer upcalls.</p>
 */
public final class MobileHarnessCApi {

    public static final int ABI_VERSION = 1;

    private static final AtomicReference<MobileHarnessEngine> ENGINE = new AtomicReference<>();
    private static final ThreadLocal<String> LAST_ERROR = ThreadLocal.withInitial(() -> "");

    private MobileHarnessCApi() {
    }

    @CEntryPoint(name = "kmh_abi_version")
    public static int kmhAbiVersion(IsolateThread thread) {
        return ABI_VERSION;
    }

    @CEntryPoint(name = "kmh_create_isolate", builtin = CEntryPoint.Builtin.CREATE_ISOLATE)
    public static native IsolateThread kmhCreateIsolate();

    @CEntryPoint(name = "kmh_attach_thread", builtin = CEntryPoint.Builtin.ATTACH_THREAD)
    public static native IsolateThread kmhAttachThread(Isolate isolate);

    @CEntryPoint(name = "kmh_detach_thread", builtin = CEntryPoint.Builtin.DETACH_THREAD)
    public static native int kmhDetachThread(IsolateThread thread);

    @CEntryPoint(name = "kmh_tear_down_isolate", builtin = CEntryPoint.Builtin.TEAR_DOWN_ISOLATE)
    public static native int kmhTearDownIsolate(IsolateThread thread);

    @CEntryPoint(name = "kmh_init")
    public static int kmhInit(
            IsolateThread thread,
            CCharPointer userHome,
            CCharPointer workDir,
            CCharPointer caCertsPem) {
        try {
            LAST_ERROR.set("");
            String homeStr = userHome.isNull() ? "" : CTypeConversion.toJavaString(userHome);
            if (homeStr.isBlank()) {
                LAST_ERROR.set("kmh_init requires a non-empty userHome path");
                return -1;
            }
            String workStr = workDir.isNull() ? "" : CTypeConversion.toJavaString(workDir);
            String pemStr = caCertsPem.isNull() ? "" : CTypeConversion.toJavaString(caCertsPem);

            MobileHarnessEngine created = new MobileHarnessEngine(
                    Path.of(homeStr),
                    workStr.isBlank() ? null : Path.of(workStr),
                    pemStr);
            MobileHarnessEngine previous = ENGINE.getAndSet(created);
            if (previous != null) {
                previous.close();
            }
            return 0;
        } catch (Throwable t) {
            LAST_ERROR.set(failureDetails(t));
            return -1;
        }
    }

    @CEntryPoint(name = "kmh_shutdown")
    public static int kmhShutdown(IsolateThread thread) {
        try {
            MobileHarnessEngine engine = ENGINE.getAndSet(null);
            if (engine != null) {
                engine.close();
            }
            return 0;
        } catch (Throwable t) {
            LAST_ERROR.set(failureDetails(t));
            return -1;
        }
    }

    @CEntryPoint(name = "kmh_call")
    public static CCharPointer kmhCall(
            IsolateThread thread,
            CCharPointer method,
            CCharPointer paramsJson) {
        try {
            MobileHarnessEngine engine = ENGINE.get();
            if (engine == null) {
                return copyToUnmanaged("{\"ok\":false,\"error\":\"Mobile harness not initialized\"}");
            }
            String m = method.isNull() ? "" : CTypeConversion.toJavaString(method);
            String p = paramsJson.isNull() ? "{}" : CTypeConversion.toJavaString(paramsJson);
            return copyToUnmanaged(engine.callJson(m, p));
        } catch (Throwable t) {
            LAST_ERROR.set(failureDetails(t));
            return copyToUnmanaged("{\"ok\":false,\"error\":\"" + escapeJson(t.getMessage()) + "\"}");
        }
    }

    @CEntryPoint(name = "kmh_chat_start")
    public static CCharPointer kmhChatStart(IsolateThread thread, CCharPointer paramsJson) {
        try {
            MobileHarnessEngine engine = ENGINE.get();
            if (engine == null) {
                return copyToUnmanaged("{\"ok\":false,\"error\":\"Mobile harness not initialized\"}");
            }
            String p = paramsJson.isNull() ? "{}" : CTypeConversion.toJavaString(paramsJson);
            return copyToUnmanaged(engine.startChatTurn(p));
        } catch (Throwable t) {
            LAST_ERROR.set(failureDetails(t));
            return copyToUnmanaged("{\"ok\":false,\"error\":\"" + escapeJson(t.getMessage()) + "\"}");
        }
    }

    @CEntryPoint(name = "kmh_chat_poll")
    public static CCharPointer kmhChatPoll(IsolateThread thread, CCharPointer turnId, long timeoutMs) {
        try {
            MobileHarnessEngine engine = ENGINE.get();
            if (engine == null) {
                return copyToUnmanaged("{\"ok\":false,\"error\":\"Mobile harness not initialized\"}");
            }
            String id = turnId.isNull() ? "" : CTypeConversion.toJavaString(turnId);
            return copyToUnmanaged(engine.pollChatEvents(id, timeoutMs));
        } catch (Throwable t) {
            LAST_ERROR.set(failureDetails(t));
            return copyToUnmanaged("{\"ok\":false,\"error\":\"" + escapeJson(t.getMessage()) + "\"}");
        }
    }

    @CEntryPoint(name = "kmh_chat_tool_result")
    public static CCharPointer kmhChatToolResult(
            IsolateThread thread,
            CCharPointer turnId,
            CCharPointer callId,
            CCharPointer resultJson,
            int isError) {
        try {
            MobileHarnessEngine engine = ENGINE.get();
            if (engine == null) {
                return copyToUnmanaged("{\"ok\":false,\"error\":\"Mobile harness not initialized\"}");
            }
            String id = turnId.isNull() ? "" : CTypeConversion.toJavaString(turnId);
            String cId = callId.isNull() ? "" : CTypeConversion.toJavaString(callId);
            String res = resultJson.isNull() ? "" : CTypeConversion.toJavaString(resultJson);
            return copyToUnmanaged(engine.submitHostToolResult(id, cId, res, isError != 0));
        } catch (Throwable t) {
            LAST_ERROR.set(failureDetails(t));
            return copyToUnmanaged("{\"ok\":false,\"error\":\"" + escapeJson(t.getMessage()) + "\"}");
        }
    }

    @CEntryPoint(name = "kmh_chat_cancel")
    public static CCharPointer kmhChatCancel(IsolateThread thread, CCharPointer turnId) {
        try {
            MobileHarnessEngine engine = ENGINE.get();
            if (engine == null) {
                return copyToUnmanaged("{\"ok\":false,\"error\":\"Mobile harness not initialized\"}");
            }
            String id = turnId.isNull() ? "" : CTypeConversion.toJavaString(turnId);
            return copyToUnmanaged(engine.cancelChatTurn(id));
        } catch (Throwable t) {
            LAST_ERROR.set(failureDetails(t));
            return copyToUnmanaged("{\"ok\":false,\"error\":\"" + escapeJson(t.getMessage()) + "\"}");
        }
    }

    @CEntryPoint(name = "kmh_last_error")
    public static CCharPointer kmhLastError(IsolateThread thread) {
        try {
            String err = LAST_ERROR.get();
            return copyToUnmanaged(err == null || err.isBlank() ? "No native harness error recorded" : err);
        } catch (Throwable ignored) {
            return WordFactory.nullPointer();
        }
    }

    @CEntryPoint(name = "kmh_free")
    public static void kmhFree(IsolateThread thread, CCharPointer ptr) {
        if (!ptr.isNull()) {
            UnmanagedMemory.free(ptr);
        }
    }

    private static CCharPointer copyToUnmanaged(String value) {
        byte[] utf8 = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        CCharPointer buf = UnmanagedMemory.malloc(utf8.length + 1);
        for (int i = 0; i < utf8.length; i++) {
            buf.write(i, utf8[i]);
        }
        buf.write(utf8.length, (byte) 0);
        return buf;
    }

    private static String failureDetails(Throwable t) {
        StringBuilder sb = new StringBuilder();
        sb.append(t.getClass().getName());
        if (t.getMessage() != null && !t.getMessage().isBlank()) {
            sb.append(": ").append(t.getMessage());
        }
        return sb.toString();
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }
}
