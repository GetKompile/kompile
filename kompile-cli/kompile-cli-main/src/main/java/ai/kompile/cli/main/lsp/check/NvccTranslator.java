/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.lsp.check;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rewrites an nvcc compile row into the clang CUDA command clangd can parse.
 *
 * <p>clangd runs clang's own CUDA frontend; it cannot drive nvcc's cudafe++/cicc/ptxas.
 * Everything that shapes the front-end parse is carried over — include paths, macros,
 * forced includes, the language standard, GPU architectures, relocatable device code — and
 * nvcc-only code-generation/driver options are dropped. The result is a host+device
 * syntax/sema check under clang, not a proof that nvcc's device code generation succeeds.</p>
 */
final class NvccTranslator {

    private static final Pattern SM = Pattern.compile("(?:sm|compute)_(\\d+[a-z]?)");

    /** nvcc options that take their value as the NEXT argument when written without '='. */
    private static final Set<String> VALUE_OPTIONS = Set.of(
            "-o", "--output-file", "-gencode", "--generate-code", "-arch", "--gpu-architecture",
            "-code", "--gpu-code", "-ccbin", "--compiler-bindir", "-Xcompiler", "--compiler-options",
            "-Xptxas", "--ptxas-options", "-Xlinker", "--linker-options", "-Xcudafe", "-Xnvlink",
            "--nvlink-options", "-Xarchive", "--archive-options", "-maxrregcount", "--maxrregcount",
            "--default-stream", "-default-stream", "-t", "--threads", "-x", "--x", "-MF",
            "--dependency-output", "-MT", "--dependency-target-name", "-MQ", "-I", "--include-path",
            "-isystem", "--system-include", "-iquote", "-idirafter", "-D", "--define-macro", "-U",
            "--undefine-macro", "-include", "--pre-include", "-L", "--library-path", "-l", "--library",
            "-odir", "--output-directory", "--keep-dir", "-keep-dir", "-std", "--std", "-cudart",
            "--cudart", "-cudadevrt", "--cudadevrt", "-diag-suppress", "--diag-suppress",
            "-diag-warn", "--diag-warn", "-diag-error", "--diag-error", "-split-compile",
            "--split-compile", "-rdc", "--relocatable-device-code", "-ftz", "--ftz", "-prec-div",
            "--prec-div", "-prec-sqrt", "--prec-sqrt", "-fmad", "--fmad", "-Werror", "--Werror",
            "-lineinfo-level", "-time", "--time", "-run-args", "--run-args", "-optf", "--options-file");

    private NvccTranslator() {
    }

    /** True if {@code driver} names an nvcc binary. */
    static boolean isNvcc(String driver) {
        String name = Path.of(driver).getFileName().toString();
        return name.equals("nvcc") || name.matches("nvcc-[0-9.]+");
    }

    /**
     * @param args the expanded nvcc argument vector (response files already inlined); {@code args[0]} is nvcc
     * @param source the row's source file, kept as the single input operand
     */
    static List<String> toClang(List<String> args, Path source) {
        List<String> out = new ArrayList<>();
        out.add("clang++");
        out.add("-x");
        out.add("cuda");
        Path nvcc = Path.of(args.get(0));
        if (nvcc.isAbsolute() && nvcc.getParent() != null && nvcc.getParent().getParent() != null) {
            out.add("--cuda-path=" + nvcc.getParent().getParent());
        }
        // Parsing only: no libdevice / CUDA runtime is linked, and a toolkit newer than this
        // clang's known version table is not a parse failure.
        out.add("-nocudalib");
        out.add("-Wno-unknown-cuda-version");

        Set<String> arches = new LinkedHashSet<>();
        String std = null;
        boolean rdc = false;
        List<String> front = new ArrayList<>();
        for (int i = 1; i < args.size(); i++) {
            String arg = args.get(i);
            String name = optionName(arg);
            String value = optionValue(arg, name);
            if (value == null && VALUE_OPTIONS.contains(name) && arg.equals(name) && i + 1 < args.size()) {
                value = args.get(++i);
            }
            switch (name) {
                case "-I", "--include-path" -> addJoined(front, "-I", value);
                case "-isystem", "--system-include" -> addPair(front, "-isystem", value);
                case "-iquote" -> addPair(front, "-iquote", value);
                case "-idirafter" -> addPair(front, "-idirafter", value);
                case "-D", "--define-macro" -> addJoined(front, "-D", value);
                case "-U", "--undefine-macro" -> addJoined(front, "-U", value);
                case "-include", "--pre-include" -> addPair(front, "-include", value);
                case "-std", "--std" -> std = value;
                case "-gencode", "--generate-code" -> collectArches(value, arches);
                case "-arch", "--gpu-architecture", "-code", "--gpu-code" -> collectArches(value, arches);
                case "-rdc", "--relocatable-device-code" -> rdc = rdc || "true".equals(value);
                case "-dc", "--device-c" -> rdc = true;
                case "-Xcompiler", "--compiler-options" -> {
                    if (value != null) {
                        for (String host : value.split(",")) {
                            String hostStd = keepHostFlag(host.trim(), front);
                            if (hostStd != null) {
                                std = hostStd;
                            }
                        }
                    }
                }
                case "-c", "--compile" -> out.add("-c");
                case "-o", "--output-file" -> {
                    if (value != null) {
                        out.add("-o");
                        out.add(value);
                    }
                }
                default -> {
                    if (!arg.startsWith("-")) {
                        // The input operand; anything else non-option was a consumed value.
                        if (Path.of(arg).getFileName().equals(source.getFileName())) {
                            front.add(arg);
                        }
                    } else if (arg.startsWith("-std=")) {
                        std = arg.substring("-std=".length());
                    } else if (arg.startsWith("-D") || arg.startsWith("-U") || arg.startsWith("-I")) {
                        front.add(arg);
                    } else if (arg.startsWith("-f") && !arg.equals("-fopenmp") && !arg.startsWith("-fPIC")
                            && !arg.startsWith("-fpic")) {
                        // -forward-unknown-to-host-compiler passes these to the host: keep the
                        // language-shaping -f flags clang also understands.
                        if (!arg.startsWith("-forward-")) {
                            front.add(arg);
                        }
                    }
                    // Every other nvcc driver/codegen option is dropped.
                }
            }
        }
        if (std != null && !std.isBlank()) {
            out.add("-std=" + std.trim());
        }
        if (rdc) {
            out.add("-fgpu-rdc");
        }
        for (String arch : arches) {
            out.add("--cuda-gpu-arch=sm_" + arch);
        }
        out.addAll(front);
        return out;
    }

    private static String optionName(String arg) {
        if (!arg.startsWith("-")) {
            return arg;
        }
        int eq = arg.indexOf('=');
        String head = eq > 0 ? arg.substring(0, eq) : arg;
        // Joined single-letter forms: -Ifoo, -DX=1, -Ubar
        if (head.length() > 2 && (head.startsWith("-I") || head.startsWith("-D") || head.startsWith("-U"))
                && !head.startsWith("-include") && !head.startsWith("-isystem") && !head.startsWith("-iquote")
                && !head.startsWith("-idirafter")) {
            return head.substring(0, 2);
        }
        return head;
    }

    private static String optionValue(String arg, String name) {
        if (!arg.startsWith("-") || arg.equals(name)) {
            return null;
        }
        if (arg.startsWith(name + "=")) {
            return arg.substring(name.length() + 1);
        }
        if (name.length() == 2 && arg.startsWith(name)) {
            return arg.substring(2);
        }
        return null;
    }

    private static void collectArches(String value, Set<String> arches) {
        if (value == null) {
            return;
        }
        Matcher m = SM.matcher(value);
        String last = null;
        while (m.find()) {
            last = m.group(1);
            if (value.contains("code=") && m.start() > value.indexOf("code=")) {
                arches.add(last);
            }
        }
        // "-arch=sm_86" / "arch=compute_86" alone: take the architecture that was named.
        if (!value.contains("code=") && last != null) {
            arches.add(last);
        }
    }

    /** Keep a forwarded host-compiler flag that shapes parsing; returns a -std value if it is one. */
    private static String keepHostFlag(String host, List<String> front) {
        if (host.startsWith("-std=")) {
            return host.substring("-std=".length());
        }
        if (host.startsWith("-D") || host.startsWith("-U") || host.startsWith("-I")) {
            front.add(host);
        }
        return null;
    }

    private static void addPair(List<String> out, String flag, String value) {
        if (value != null && !value.isEmpty()) {
            out.add(flag);
            out.add(value);
        }
    }

    private static void addJoined(List<String> out, String flag, String value) {
        if (value != null && !value.isEmpty()) {
            out.add(flag + value);
        }
    }
}
