package ai.kompile.pipeline.serving.subprocess;

import io.github.classgraph.ClassGraph;
import io.github.classgraph.ScanResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Build-time helper invoked by {@code exec-maven-plugin} at {@code process-classes}
 * to bake the SameDiff importer {@link ClassGraph} scan into
 * {@code target/classes/sdx-classgraph-scan.json}.
 *
 * <p>Baking the scan directly from {@code kompile-pipeline-serving}'s own classpath
 * avoids depending on the unpublished {@code sdx-aot} artifact on Maven Central
 * Snapshots, eliminates runtime full-JAR ClassGraph scanning (which OOMs under
 * low-heap profiles like Pi 4 {@code -Xmx512m}), and supplies the same pre-baked
 * scan to both the JVM shaded {@code -exec.jar} and the GraalVM native image.</p>
 */
public final class PipelineClassGraphScanBaker {

    private PipelineClassGraphScanBaker() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args[0] == null || args[0].isBlank()) {
            throw new IllegalArgumentException("Expected output file path argument");
        }
        Path out = Paths.get(args[0]);
        Path parent = out.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (ScanResult scan = new ClassGraph()
                .overrideClassLoaders(PipelineClassGraphScanBaker.class.getClassLoader())
                .ignoreParentClassLoaders()
                .disableModuleScanning()
                .enableMethodInfo()
                .enableAnnotationInfo()
                .enableClassInfo()
                .acceptPackages(
                        "org.nd4j.samediff.frameworkimport",
                        "org.eclipse.deeplearning4j")
                .scan()) {
            String json = scan.toJSON();
            if (scan.getAllClasses().isEmpty()) {
                throw new IllegalStateException(
                        "ClassGraph scan found 0 classes in org.nd4j.samediff.frameworkimport / org.eclipse.deeplearning4j");
            }
            Files.write(out, json.getBytes(StandardCharsets.UTF_8));
            System.out.println("Baked SameDiff importer ClassGraph scan: " + out
                    + " (" + scan.getAllClasses().size() + " classes, " + Files.size(out) + " bytes)");
        }
    }
}
