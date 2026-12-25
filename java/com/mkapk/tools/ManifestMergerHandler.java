package com.mkapk.tools;

import com.android.manifmerger.ManifestMerger2;
import com.android.manifmerger.ManifestSystemProperty;
import com.android.manifmerger.MergingReport;
import com.android.utils.ILogger;

import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

public final class ManifestMergerHandler implements ToolHandler {

    @Override
    public boolean execute(
            String[] args,
            PrintStream outStream,
            PrintStream errStream
    ) throws Exception {

        String minSdk = null;
        String targetSdk = null;

        List<File> manifestFiles = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];

            switch (arg) {
                case "--min-sdk":
                    if (++i >= args.length) {
                        errStream.println(
                                "ManifestMerger: Missing value for --min-sdk"
                        );
                        return false;
                    }
                    minSdk = args[i];
                    break;

                case "--target-sdk":
                    if (++i >= args.length) {
                        errStream.println(
                                "ManifestMerger: Missing value for --target-sdk"
                        );
                        return false;
                    }
                    targetSdk = args[i];
                    break;

                case "--jar":
                    // Retained for backward compatibility with existing
                    // MKAPK build scripts.
                    //
                    // ManifestMerger2 does not require application JAR
                    // scanning for manifest conflict resolution.
                    if (++i >= args.length) {
                        errStream.println(
                                "ManifestMerger: Missing value for --jar"
                        );
                        return false;
                    }

                    outStream.println(
                            "[INFO] ManifestMerger: Ignoring legacy --jar argument."
                    );
                    break;

                default:
                    if (arg.startsWith("--")) {
                        errStream.println(
                                "ManifestMerger: Unknown option: " + arg
                        );
                        return false;
                    }

                    manifestFiles.add(new File(arg));
                    break;
            }
        }

        if (manifestFiles.size() < 2) {
            errStream.println(
                    "Usage: manifestmerger " +
                    "[--min-sdk <val>] " +
                    "[--target-sdk <val>] " +
                    "<mainManifest> " +
                    "<outputManifest> " +
                    "[libraryManifests...]"
            );
            return false;
        }

        File mainManifest = manifestFiles.get(0);
        File outputManifest = manifestFiles.get(1);

        if (!mainManifest.isFile() || !mainManifest.canRead()) {
            errStream.println(
                    "ManifestMerger: Main manifest does not exist " +
                    "or cannot be read: " + mainManifest
            );
            return false;
        }

        // Preserve the exact library manifest ordering supplied by
        // the dependency-resolution/build pipeline.
        List<File> libraryManifests = new ArrayList<>(
                manifestFiles.subList(2, manifestFiles.size())
        );

        for (File libraryManifest : libraryManifests) {
            if (!libraryManifest.isFile()
                    || !libraryManifest.canRead()) {

                errStream.println(
                        "ManifestMerger: Library manifest does not exist " +
                        "or cannot be read: " + libraryManifest
                );
                return false;
            }
        }

        ILogger logger = new ILogger() {

            @Override
            public void error(
                    Throwable throwable,
                    String messageFormat,
                    Object... args
            ) {
                if (messageFormat != null) {
                    errStream.printf(
                            "[ERROR] " + messageFormat + "%n",
                            args
                    );
                }

                if (throwable != null) {
                    throwable.printStackTrace(errStream);
                }
            }

            @Override
            public void warning(
                    String messageFormat,
                    Object... args
            ) {
                if (messageFormat != null) {
                    outStream.printf(
                            "[WARN] " + messageFormat + "%n",
                            args
                    );
                }
            }

            @Override
            public void info(
                    String messageFormat,
                    Object... args
            ) {
                if (messageFormat != null) {
                    outStream.printf(
                            "[INFO] " + messageFormat + "%n",
                            args
                    );
                }
            }

            @Override
            public void verbose(
                    String messageFormat,
                    Object... args
            ) {
                // Verbose logging intentionally disabled.
            }
        };

        try {
            outStream.println(
                    "[INFO] ManifestMerger: Starting application manifest merge."
            );

            ManifestMerger2.Invoker invoker =
                    ManifestMerger2.newMerger(
                            mainManifest,
                            logger,
                            ManifestMerger2.MergeType.APPLICATION
                    );

            // Match Android Gradle Plugin's application manifest
            // processing behavior: remove tools declarations after
            // they have been applied during merging.
            //
            // Do NOT enable HANDLE_VALUE_CONFLICTS_AUTOMATICALLY.
            invoker.withFeatures(
                    ManifestMerger2.Invoker.Feature.REMOVE_TOOLS_DECLARATIONS
            );

            // Inject SDK values only when explicitly provided by the
            // build configuration. Otherwise, let ManifestMerger2
            // process the manifest's own uses-sdk declarations.
            if (minSdk != null && !minSdk.trim().isEmpty()) {
                invoker.setOverride(
                        ManifestSystemProperty.UsesSdk.MIN_SDK_VERSION,
                        minSdk
                );
            }

            if (targetSdk != null
                    && !targetSdk.trim().isEmpty()
                    && !"-1".equals(targetSdk.trim())) {

                invoker.setOverride(
                        ManifestSystemProperty.UsesSdk.TARGET_SDK_VERSION,
                        targetSdk
                );
            }

            // Add library manifests in their supplied dependency order.
            // ManifestMerger2 handles their priority and merge semantics.
            for (File libraryManifest : libraryManifests) {
                invoker.addLibraryManifest(libraryManifest);
            }

            outStream.println(
                    "[INFO] ManifestMerger: Processing " +
                    (libraryManifests.size() + 1) +
                    " manifest(s)."
            );

            MergingReport report = invoker.merge();

            // Log the merger's native diagnostics.
            report.log(logger);

            if (report.getResult().isError()) {
                errStream.println(
                        "[ERROR] ManifestMerger: Manifest merging failed."
                );
                return false;
            }

            String mergedXml = report.getMergedDocument(
                    MergingReport.MergedManifestKind.MERGED
            );

            if (mergedXml == null || mergedXml.isEmpty()) {
                errStream.println(
                        "[ERROR] ManifestMerger: Merged document is empty."
                );
                return false;
            }

            // Ensure the output directory exists.
            File outputParent = outputManifest.getAbsoluteFile().getParentFile();

            if (outputParent != null && !outputParent.exists()) {
                if (!outputParent.mkdirs() && !outputParent.isDirectory()) {
                    errStream.println(
                            "[ERROR] ManifestMerger: Cannot create output directory: " +
                            outputParent
                    );
                    return false;
                }
            }

            // Write the actual ManifestMerger2 output without
            // additional DOM transformations or component pruning.
            Files.write(
                    outputManifest.toPath(),
                    mergedXml.getBytes(StandardCharsets.UTF_8)
            );

            outStream.println(
                    "[INFO] ManifestMerger: Successfully merged manifest: " +
                    outputManifest
            );

            return true;

        } catch (Exception e) {
            errStream.println(
                    "[ERROR] ManifestMerger: " + e.getMessage()
            );

            e.printStackTrace(errStream);
            return false;
        }
    }
}
