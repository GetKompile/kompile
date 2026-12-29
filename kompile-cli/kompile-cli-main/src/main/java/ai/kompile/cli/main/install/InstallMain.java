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

package ai.kompile.cli.main.install;

import ai.kompile.cli.main.Info;
import org.apache.commons.io.FileUtils;
import org.nd4j.common.io.ResumableDownloader;
import picocli.CommandLine;

import java.io.File;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicLong;
@CommandLine.Command(name = "install", description = "Install Kompile development dependencies and components.", mixinStandardHelpOptions = true, subcommands = {
        InstallGraalvm.class,
        InstallPython.class,
        InstallMaven.class,
        InstallAll.class,
        InstallGitXet.class,
        NativeToolsCompilation.class,
        ListPropertyPrograms.class,
        OpenBlasInstaller.class,
        InstallHeaders.class,
        InstallPythonWrappers.class,
        InstallLocalRuntime.class,
        InstallContextualIntelligence.class,
        InstallCodingTools.class,
        InstallKourier.class,
        InstallCrawlManager.class,
        InstallDistribution.class,
        InstallKompileApp.class,
        InstallModelStaging.class,
        InstallPipelineServing.class,
        ListComponentsCommand.class
})
public class InstallMain implements Callable<Integer> {
    public InstallMain() {
    }


    private static final ResumableDownloader SHARED_DOWNLOADER = new ResumableDownloader();

    /**
     * Download and load a model from the model zoo using the given file name
     * for the given framework
     * @param url the framework to load from
     * @param filePath the absolute path of the file to load
     * @param forceDownload whether to force the download
     * @return the downloaded file path
     */
    public static File downloadTo(String url,String filePath,boolean forceDownload) throws Exception {
        File destFile = new File(filePath);
        System.out.println("Downloading file to " + destFile.getAbsolutePath());
        if(destFile.getParentFile() != null && !destFile.getParentFile().exists()) {
            destFile.getParentFile().mkdirs();
        }
        if(forceDownload && destFile.exists()) {
            destFile.delete();
        }
        if(!destFile.exists()) {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                Path destPath = destFile.toPath().toAbsolutePath().normalize();
                Files.deleteIfExists(destPath);
                ResumableDownloader.DownloadPolicy policy = DistributionArchiveInstaller.defaultPolicy()
                        .toBuilder()
                        .computeSha256(false)
                        .build();
                ResumableDownloader.DownloadRequest request = ResumableDownloader.DownloadRequest
                        .builder(uri, destPath)
                        .header("User-Agent", "kompile-cli")
                        .build();
                AtomicLong lastPrintMs = new AtomicLong(0);
                SHARED_DOWNLOADER.download(request, policy, event -> {
                    if (event.getType() == ResumableDownloader.EventType.PROGRESS) {
                        long now = System.currentTimeMillis();
                        long prev = lastPrintMs.get();
                        if (now - prev >= 1500 && lastPrintMs.compareAndSet(prev, now)) {
                            String pct = event.getTotalBytes() > 0
                                    ? String.format(Locale.ROOT, " (%.1f%%)",
                                    (event.getBytesDownloaded() * 100.0) / event.getTotalBytes())
                                    : "";
                            String rate = event.getBytesPerSecond() > 0
                                    ? String.format(Locale.ROOT, " @ %.1f MB/s",
                                    event.getBytesPerSecond() / (1024.0 * 1024.0))
                                    : "";
                            System.out.println("  " + destFile.getName() + ": "
                                    + event.getBytesDownloaded()
                                    + (event.getTotalBytes() > 0 ? " / " + event.getTotalBytes() : "")
                                    + pct + rate);
                        }
                    }
                }, new ResumableDownloader.CancellationHandle());
            } else {
                FileUtils.copyURLToFile(uri.toURL(), destFile, 30_000, 120_000);
            }
        }

        return destFile;
    }


    /**
     * Download and load a file to the given path.
     * This method will also prefix the kompile path automatically.
     * If you don't need this, use {@link #downloadTo(String, String, boolean)}
     * @param url the url to load from
     * @param name the name of the file to load
     * @param forceDownload whether to force the download
     * @return the local file path
     */
    public static File downloadAndLoadFrom(String url,String name,boolean forceDownload) throws Exception {
        File destFile = new File(Info.homeDirectory(),name);
        return downloadTo(url,new File(destFile.getParentFile(),name).getAbsolutePath(),forceDownload);
    }



    @Override
    public Integer call() throws Exception {
        CommandLine commandLine = new CommandLine(new InstallMain());
        commandLine.usage(System.err);
        return 0;
    }
}