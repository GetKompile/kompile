package ai.kompile.app.subprocess;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubprocessBackendResolverTest {

    @TempDir
    Path tempDir;

    @Test
    void recognizesNonCudaAcceleratorBackendsInsideShadedLocalRuntimeJar() throws Exception {
        for (String backendClass : List.of(
                "org.nd4j.linalg.jcublas.JCublasBackend",
                "org.nd4j.linalg.vulkan.VulkanBackend",
                "org.nd4j.linalg.zluda.ZludaBackend",
                "org.nd4j.linalg.tpu.TpuBackend",
                "org.nd4j.linalg.hexagon.HexagonBackend",
                "org.nd4j.linalg.openvino.OpenVinoBackend")) {
            Path jar = fakeShadedRuntimeJar(
                    "kompile-local-runtime-" + backendClass.substring(backendClass.lastIndexOf('.') + 1) + ".jar",
                    List.of("org.nd4j.linalg.cpu.nativecpu.CpuBackend", backendClass));
            Set<String> classpath = new LinkedHashSet<>(List.of(jar.toString()));

            SubprocessBackendResolver.BackendResolution resolution =
                    SubprocessBackendResolver.augmentClasspathForBackend(classpath, true, "EMBEDDING");

            assertTrue(resolution.isCudaRequested());
            assertTrue(resolution.getCudaJarsAdded().isEmpty(), backendClass + ": should not inject extra jars");
            assertTrue(resolution.getCpuEntriesRemoved().isEmpty(), backendClass + ": should not remove shaded jar");
            assertEquals(Set.of(jar.toString()), classpath);
            assertTrue(resolution.getReason().contains("already present"), resolution.getReason());
        }
    }

    @Test
    void classifiesCpuAndAcceleratorDescriptorsAccurately() {
        assertFalse(SubprocessBackendResolver.isAcceleratorDeviceType("CPU"));
        assertFalse(SubprocessBackendResolver.isAcceleratorDeviceType(
                SubprocessBackendResolver.SERVICES_REGISTERED_MARKER
                        + "org.nd4j.linalg.cpu.nativecpu.CpuBackend"));
        assertTrue(SubprocessBackendResolver.isAcceleratorDeviceType("CUDA_GPU"));
        assertTrue(SubprocessBackendResolver.isAcceleratorDeviceType("VULKAN"));
        assertTrue(SubprocessBackendResolver.isAcceleratorDeviceType(
                SubprocessBackendResolver.SERVICES_REGISTERED_MARKER
                        + "org.nd4j.linalg.vulkan.VulkanBackend"));
    }

    private Path fakeShadedRuntimeJar(String name, List<String> backends) throws Exception {
        Path jar = tempDir.resolve(name);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(SubprocessBackendResolver.BACKEND_SERVICES_FILE));
            out.write((String.join("\n", backends) + "\n").getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new JarEntry(SubprocessBackendResolver.NDARRAY_API_CLASS));
            out.write(new byte[]{0});
            out.closeEntry();
        }
        return jar;
    }
}
