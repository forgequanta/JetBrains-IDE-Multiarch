/*
 * Copyright 2025 Glavo
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.glavo.build.transformer;

import com.google.gson.*;
import com.sun.jna.Native;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.glavo.build.Arch;
import org.glavo.build.Product;
import org.glavo.build.util.IOBuffer;
import org.glavo.build.util.OpenHelper;
import org.glavo.build.tasks.TransformIDE;
import org.glavo.build.util.Utils;
import org.glavo.classfile.ClassFile;
import org.glavo.classfile.ClassModel;
import org.glavo.classfile.ClassTransform;
import org.glavo.classfile.constantpool.PoolEntry;
import org.glavo.classfile.constantpool.StringEntry;
import org.glavo.classfile.instruction.ConstantInstruction;
import org.gradle.api.GradleException;
import org.gradle.api.logging.Logger;
import org.gradle.api.logging.Logging;
import org.jetbrains.annotations.MustBeInvokedByOverriders;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.zip.*;

import static java.util.Objects.requireNonNullElse;

public abstract class IDETransformer implements AutoCloseable {
    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    public static final Logger LOGGER = Logging.getLogger(IDETransformer.class);

    protected final TransformIDE task;
    protected final Product product;
    protected final Arch baseArch;
    protected final Arch targetArch;

    protected final ZipFile nativesZip;
    protected final TarArchiveInputStream tarInput;
    protected final TarArchiveOutputStream tarOutput;

    private final Path targetFile;
    private final Path tempTarFile;
    private final BufferedOutputStream tarFileStream;

    protected final IOBuffer buffer = new IOBuffer();

    /** Files that do not exist in the original IDE distribution and must be added. */
    private final Map<String, byte[]> additionalFiles = new HashMap<>();

    private final OpenHelper helper = new OpenHelper();

    public IDETransformer(TransformIDE task) throws Throwable {
        this.task = task;

        this.product = task.getIDEProduct().get();
        this.baseArch = task.getIDEBaseArch().get();
        this.targetArch = task.getIDETargetArch().get();

        try {
            this.nativesZip = helper.register(new ZipFile(task.getIDENativesZipFile().get().getAsFile()));
            this.tarInput = helper.register(new TarArchiveInputStream(
                    helper.register(new GZIPInputStream(
                            helper.register(Files.newInputStream(task.getIDEBaseTar().get().getAsFile().toPath()))))));

            this.targetFile = task.getTargetFile().get().getAsFile().toPath();
            Files.createDirectories(targetFile.getParent());
            this.tempTarFile = targetFile.resolveSibling(targetFile.getFileName() + ".tmp");

            this.tarFileStream = helper.register(new BufferedOutputStream(Files.newOutputStream(tempTarFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)));
            this.tarOutput = helper.register(new TarArchiveOutputStream(tarFileStream));
            tarOutput.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
        } catch (Throwable e) {
            helper.onException(e);
            throw e;
        }
    }

    protected final FileTransformer.Replace getNativeReplacement(String path) throws IOException {
        return getNativeReplacement(path, null);
    }

    protected final FileTransformer.Replace getNativeReplacement(String path, @Nullable String targetPath) throws IOException {
        ZipEntry entry = nativesZip.getEntry(path);
        if (entry == null) {
            throw new GradleException("Missing " + path);
        }

        return new FileTransformer.Replace(nativesZip.getInputStream(entry).readAllBytes(), targetPath);
    }

    private static void putOptional(Map<String, FileTransformer> transformers, String path, FileTransformer transformer) {
        transformers.put(path, new FileTransformer.Optional(transformer));
    }

    private FileTransformer.Replace getOptionalNativeReplacement(String path, String targetPath) throws IOException {
        ZipEntry entry = nativesZip.getEntry(path);
        if (entry == null) {
            return null;
        }
        return new FileTransformer.Replace(nativesZip.getInputStream(entry).readAllBytes(), targetPath);
    }

    private void putOptionalNativeReplacement(Map<String, FileTransformer> transformers,
                                              String path, String nativeName, String targetPath) throws IOException {
        FileTransformer.Replace replacement = getOptionalNativeReplacement(nativeName, targetPath);
        if (replacement != null) {
            putOptional(transformers, path, replacement);
        }
    }

    private void processAdditionalJvmArguments(JsonObject obj) {
        JsonElement additionalJvmArgumentsElement = obj.get("additionalJvmArguments");
        if (additionalJvmArgumentsElement == null) {
            return;
        }

        String baseArchName = baseArch.normalize();
        String targetArchName = targetArch.normalize();
        String jnaBaseSuffix = "/jna/" + baseArchName;
        boolean nonJbrTarget = targetArch == Arch.LOONGARCH64 || targetArch == Arch.RISCV64;

        JsonArray original = additionalJvmArgumentsElement.getAsJsonArray();
        JsonArray additionalJvmArguments = new JsonArray();
        boolean jnaPatched = false;
        boolean hasFsNotifier = false;

        for (JsonElement element : original) {
            String arg = element.getAsString();

            // The MultiRoutingFileSystemProvider is incompatible with the JDK's
            // UnixDomainSocketAddress implementation used by Station.
            if (nonJbrTarget && arg.startsWith("-Djava.nio.file.spi.DefaultFileSystemProvider=")) {
                continue;
            }

            // The JNA directory was moved from "lib/jna" to "plugins/jna-plugin/lib/jna" in 2026.3.
            if (!jnaPatched
                && arg.startsWith("-Djna.boot.library.path=$IDE_HOME/")
                && arg.endsWith(jnaBaseSuffix)) {
                String newArg = arg.substring(0, arg.length() - baseArchName.length()) + targetArchName;
                additionalJvmArguments.add(new JsonPrimitive(newArg));
                jnaPatched = true;
            } else {
                if (arg.startsWith("-Didea.filewatcher.executable.path=")) {
                    hasFsNotifier = true;
                }
                additionalJvmArguments.add(element);
            }
        }

        if (!hasFsNotifier) {
            additionalJvmArguments.add("-Didea.filewatcher.executable.path=$IDE_HOME/bin/fsnotifier");
        }

        if (nonJbrTarget) {
            additionalJvmArguments.add("-Dij.webp.test.lib.location=$IDE_HOME/plugins/webp/lib/libwebp/linux/" + targetArchName);
            additionalJvmArguments.add("-Didea.async.profiler.agent.path=$IDE_HOME/plugins/profiler-asyncOne-plugin/lib/async-profiler/" + targetArchName + "/libasyncProfiler.so");
            additionalJvmArguments.add("-Didea.async.profiler.jattach.path=$IDE_HOME/plugins/profiler-asyncOne-plugin/lib/async-profiler/" + targetArchName + "/jattach");
        }

        obj.add("additionalJvmArguments", additionalJvmArguments);
    }

    private static byte[] processOSFacadeImpl(byte[] bytes) {
        ClassFile cf = ClassFile.of();
        ClassModel cm = cf.parse(bytes);

        StringEntry cEntry = null;
        StringEntry utilEntry = null;

        for (PoolEntry entry : cm.constantPool()) {
            if (entry instanceof StringEntry stringEntry) {
                switch (stringEntry.stringValue()) {
                    case "c" -> cEntry = stringEntry;
                    case "util" -> utilEntry = stringEntry;
                }
            }
        }

        StringEntry finalCEntry = cEntry;
        StringEntry finalUtilEntry = utilEntry;

        Objects.requireNonNull(utilEntry, "utilEntry");
        Objects.requireNonNull(cEntry, "cEntry");

        ClassTransform ct = ClassTransform.transformingMethodBodies(model -> model.methodName().equalsString("<clinit>"),
                (builder, code) -> {
                    if (code instanceof ConstantInstruction.LoadConstantInstruction ldc
                        && ldc.constantEntry().index() == finalUtilEntry.index()) {
                        builder.with(ConstantInstruction.ofLoad(ldc.opcode(), finalCEntry));
                    } else {
                        builder.with(code);
                    }
                });

        return cf.transform(cm, ct);
    }

    private byte[] patchTerminalLocator(byte[] bytes) {
        String methodName = "currentPlatformLibraryPath$intellij_terminal_emulator";
        String platformPath = "linux-" + targetArch.normalize();

        ClassReader reader = new ClassReader(bytes);
        ClassWriter writer = new ClassWriter(0);
        ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor original = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals(methodName)) {
                    return original;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitCode() {
                        original.visitCode();
                        original.visitLdcInsn(platformPath);
                        original.visitInsn(Opcodes.ARETURN);
                        original.visitMaxs(1, 1);
                        original.visitEnd();
                    }
                };
            }
        };
        reader.accept(visitor, 0);
        return writer.toByteArray();
    }

    private byte[] processTerminalJar(byte[] raw) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var input = new ZipInputStream(new ByteArrayInputStream(raw));
             var output = new ZipOutputStream(buffer)) {
            boolean found = false;
            ZipEntry zipEntry;
            while ((zipEntry = input.getNextEntry()) != null) {
                if (zipEntry.getName().equals("com/intellij/terminal/emulator/impl/ghostty/bindings/LibGhosttyVtLocator.class")) {
                    found = true;
                    byte[] bytes = patchTerminalLocator(input.readAllBytes());
                    ZipEntry newEntry = new ZipEntry(zipEntry.getName());
                    newEntry.setSize(bytes.length);
                    output.putNextEntry(newEntry);
                    output.write(bytes);
                    output.closeEntry();
                } else {
                    output.putNextEntry(new ZipEntry(zipEntry));
                    this.buffer.copy(input, output);
                    output.closeEntry();
                }
            }
            if (!found) {
                return raw;
            }
        }
        return buffer.toByteArray();
    }

    private byte[] processOSFacadeJar(byte[] raw) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var input = new ZipInputStream(new ByteArrayInputStream(raw));
             var output = new ZipOutputStream(buffer)) {

            boolean foundOSFacadeImpl = false;
            ZipEntry zipEntry;
            while ((zipEntry = input.getNextEntry()) != null) {
                if (zipEntry.getName().equals("com/pty4j/unix/linux/OSFacadeImpl.class")) {
                    if (foundOSFacadeImpl) {
                        throw new GradleException("Duplicate OSFacadeImpl");
                    }
                    foundOSFacadeImpl = true;

                    byte[] bytes = processOSFacadeImpl(input.readAllBytes());

                    ZipEntry newEntry = new ZipEntry(zipEntry.getName());
                    newEntry.setSize(bytes.length);

                    output.putNextEntry(newEntry);
                    output.write(bytes);
                    output.closeEntry();
                } else {
                    output.putNextEntry(new ZipEntry(zipEntry));
                    this.buffer.copy(input, output);
                    output.closeEntry();
                }
            }

            // This jar does not contain pty4j (for example, lib/util.jar in 2026.3).
            if (!foundOSFacadeImpl) {
                return raw;
            }
        }

        return buffer.toByteArray();
    }

    @MustBeInvokedByOverriders
    protected Map<String, FileTransformer> getTransformers() throws IOException {
        Map<String, FileTransformer> transformer = new HashMap<>();
        transformer.put("bin/" + product.getLauncherName(), getNativeReplacement("xplat-launcher"));
        if (!product.isOpenSource()) {
            transformer.put("bin/remote-dev-server", getNativeReplacement("xplat-launcher"));
        }
        transformer.put("bin/fsnotifier", getNativeReplacement("fsnotifier"));
        transformer.put("bin/restarter", getNativeReplacement("restarter"));
        // transformer.put("bin/libdbm.so", getNativeReplacement("libdbm.so"));
        transformer.put("bin/libdbm.so", new FileTransformer.FilterOut(true));

        // In older versions pty4j was located in "lib/pty4j", since 2026.3 it is a bundled plugin.
        String pty4jOldPath = "lib/pty4j/linux/%s/libpty.so".formatted(baseArch.normalize());
        String pty4jNewPath = "plugins/pty4j-plugin/lib/pty4j/linux/%s/libpty.so".formatted(baseArch.normalize());
        putOptional(transformer, pty4jOldPath,
                getNativeReplacement("libpty.so", "lib/pty4j/linux/%s/libpty.so".formatted(targetArch.normalize())));
        putOptional(transformer, pty4jNewPath,
                getNativeReplacement("libpty.so", "plugins/pty4j-plugin/lib/pty4j/linux/%s/libpty.so".formatted(targetArch.normalize())));

        // https://github.com/JetBrains/intellij-community/blob/master/platform/sqlite/src/org/jetbrains/sqlite/sqliteLibLoader.kt
        // On LoongArch, CpuArch.isArm64() is false, so the IDE always searches for "linux-x86_64".
        String sqliteOldPath = "lib/native/linux-%s/libsqliteij.so".formatted(baseArch.normalize());
        String sqliteNewPath = "plugins/platform-vcs-plugin/lib/native/linux-%s/libsqliteij.so".formatted(baseArch.normalize());
        putOptional(transformer, sqliteOldPath,
                getNativeReplacement("libsqliteij.so", "lib/native/linux-x86_64/libsqliteij.so"));
        putOptional(transformer, sqliteNewPath,
                getNativeReplacement("libsqliteij.so", "plugins/platform-vcs-plugin/lib/native/linux-x86_64/libsqliteij.so"));

        // In older versions JNA was located in "lib/jna", since 2026.3 it is a bundled plugin.
        String jniDispatchPath = "linux-%s/libjnidispatch.so".formatted(targetArch.normalize());
        try (var stream = Native.class.getResourceAsStream(jniDispatchPath)) {
            if (stream == null) {
                throw new GradleException(jniDispatchPath + " not found");
            }
            byte[] jniDispatch = stream.readAllBytes();
            putOptional(transformer, "lib/jna/%s/libjnidispatch.so".formatted(baseArch.normalize()),
                    new FileTransformer.Replace(jniDispatch, "lib/jna/%s/libjnidispatch.so".formatted(targetArch.normalize())));
            putOptional(transformer, "plugins/jna-plugin/lib/jna/%s/libjnidispatch.so".formatted(baseArch.normalize()),
                    new FileTransformer.Replace(jniDispatch, "plugins/jna-plugin/lib/jna/%s/libjnidispatch.so".formatted(targetArch.normalize())));
        }

        // WebP JNI bindings.
        putOptionalNativeReplacement(transformer,
                "plugins/webp/lib/libwebp/linux/%s/libwebp_jni.so".formatted(baseArch.normalize()),
                "libwebp_jni.so",
                "plugins/webp/lib/libwebp/linux/%s/libwebp_jni.so".formatted(targetArch.normalize()));

        // async-profiler agent and its jattach helper.
        putOptionalNativeReplacement(transformer,
                "plugins/profiler-asyncOne-plugin/lib/async-profiler/%s/libasyncProfiler.so".formatted(baseArch.normalize()),
                "libasyncProfiler.so",
                "plugins/profiler-asyncOne-plugin/lib/async-profiler/%s/libasyncProfiler.so".formatted(targetArch.normalize()));
        putOptionalNativeReplacement(transformer,
                "plugins/profiler-asyncOne-plugin/lib/async-profiler/%s/jattach".formatted(baseArch.normalize()),
                "jattach",
                "plugins/profiler-asyncOne-plugin/lib/async-profiler/%s/jattach".formatted(targetArch.normalize()));

        // The upstream distribution only contains the prebuilt in-jar jattach. Add our
        // loongarch/riscv64 build as a standalone file so the profiler can use it directly.
        ZipEntry jattachEntry = nativesZip.getEntry("jattach");
        if (jattachEntry != null) {
            additionalFiles.put(
                    "plugins/profiler-asyncOne-plugin/lib/async-profiler/%s/jattach".formatted(targetArch.normalize()),
                    nativesZip.getInputStream(jattachEntry).readAllBytes());
        }

        // Terminal emulator: libghostty-vt and its architecture locator.
        putOptionalNativeReplacement(transformer,
                "plugins/terminal/libghostty-vt/linux-%s/libghostty-vt.so".formatted(baseArch.normalize()),
                "libghostty-vt.so",
                "plugins/terminal/libghostty-vt/linux-%s/libghostty-vt.so".formatted(targetArch.normalize()));
        putOptional(transformer, "plugins/terminal/lib/modules/intellij.terminal.emulator.jar",
                new FileTransformer.Transform(this::processTerminalJar));

        transformer.put("product-info.json", new FileTransformer.Transform(raw -> {
            JsonObject productInfo = GSON.fromJson(new String(raw), JsonObject.class);
            JsonObject result = new JsonObject();

            productInfo.asMap().forEach((key, value) -> {
                if (key.equals("launch")) {
                    var launchArray = (JsonArray) value;
                    if (launchArray.size() != 1) {
                        throw new GradleException("Expected exactly one launch");
                    }

                    var launch = launchArray.get(0).getAsJsonObject();
                    launch.addProperty("arch", task.getIDETargetArch().get().normalize());
                    processAdditionalJvmArguments(launch);

                    for (JsonElement element : launch.getAsJsonArray("customCommands")) {
                        processAdditionalJvmArguments(element.getAsJsonObject());
                    }

                }
                result.add(key, value);
                if (key.equals("productCode") && productInfo.get("envVarBaseName") == null) {
                    result.addProperty("envVarBaseName", product.getLauncherName().toUpperCase(Locale.ROOT).replace('-', '_'));
                }
            });

            return GSON.toJson(result).getBytes(StandardCharsets.UTF_8);
        }));

        transformer.put("bin/%s.sh".formatted(product.getLauncherName()), new FileTransformer.Transform(raw -> {
            String content = new String(raw);

            // Since 2026.3 JVM options may be stored in product-info.json instead of the shell script.
            if (!content.contains("-Didea.vendor.name=JetBrains")) {
                return raw;
            }

            boolean nonJbrTarget = targetArch == Arch.LOONGARCH64 || targetArch == Arch.RISCV64;

            if (nonJbrTarget) {
                content = String.join("\n", content.lines()
                        .filter(line -> !line.contains("-Djava.nio.file.spi.DefaultFileSystemProvider="))
                        .toList()) + "\n";
            }

            boolean jnaPatched = false;
            String[][] jnaPaths = {
                    {"$IDE_HOME/lib/jna/" + baseArch.normalize(), "$IDE_HOME/lib/jna/" + targetArch.normalize()},
                    {"$IDE_HOME/plugins/jna-plugin/lib/jna/" + baseArch.normalize(),
                            "$IDE_HOME/plugins/jna-plugin/lib/jna/" + targetArch.normalize()}
            };
            for (String[] jnaPath : jnaPaths) {
                if (content.contains(jnaPath[0])) {
                    content = content.replace(jnaPath[0], jnaPath[1]);
                    jnaPatched = true;
                }
            }

            if (!jnaPatched) {
                throw new GradleException("Missing jna option");
            }

            if (!content.contains("-Didea.filewatcher.executable.path=")) {
                content = content.replace("-Didea.vendor.name=JetBrains",
                        "-Didea.vendor.name=JetBrains \"-Didea.filewatcher.executable.path=$IDE_HOME/bin/fsnotifier\"");
            }

            if (nonJbrTarget
                && !content.contains("-Dij.webp.test.lib.location=")) {
                String targetArchName = targetArch.normalize();
                content = content.replace("-Didea.vendor.name=JetBrains",
                        "-Didea.vendor.name=JetBrains"
                                + " \"-Dij.webp.test.lib.location=$IDE_HOME/plugins/webp/lib/libwebp/linux/" + targetArchName + "\""
                                + " \"-Didea.async.profiler.agent.path=$IDE_HOME/plugins/profiler-asyncOne-plugin/lib/async-profiler/" + targetArchName + "/libasyncProfiler.so\""
                                + " \"-Didea.async.profiler.jattach.path=$IDE_HOME/plugins/profiler-asyncOne-plugin/lib/async-profiler/" + targetArchName + "/jattach\"");
            }

            return content.getBytes(StandardCharsets.UTF_8);
        }));

        if (targetArch == Arch.LOONGARCH64 || targetArch == Arch.RISCV64) {
            // The JDK on these platforms is not the JetBrains Runtime. The custom
            // MultiRoutingFileSystemProvider breaks UnixDomainSocketAddress, which
            // Station uses for cross-instance communication.
            FileTransformer removeMultiRoutingFs = new FileTransformer.Transform(raw -> {
                String content = new String(raw);
                if (!content.contains("-Djava.nio.file.spi.DefaultFileSystemProvider=")) {
                    return raw;
                }
                return (String.join("\n", content.lines()
                        .filter(line -> !line.contains("-Djava.nio.file.spi.DefaultFileSystemProvider="))
                        .toList()) + "\n").getBytes(StandardCharsets.UTF_8);
            });
            putOptional(transformer, "bin/idea64.vmoptions", removeMultiRoutingFs);
            putOptional(transformer, "bin/jetbrains_client64.vmoptions", removeMultiRoutingFs);
        }

        if (targetArch == Arch.LOONGARCH64) {
            // Some distributions do not provide libutil.so, which will prevent pty4j from working.
            // The pty4j classes were moved from "lib/util.jar" to a bundled plugin in 2026.3.
            FileTransformer pty4jPatcher = new FileTransformer.Transform(this::processOSFacadeJar);
            putOptional(transformer, "lib/util.jar", pty4jPatcher);
            putOptional(transformer, "plugins/pty4j-plugin/lib/modules/intellij.libraries.pty4j.jar", pty4jPatcher);
        }

        return transformer;
    }

    private void copyJRE(String jbrPrefix, TarArchiveInputStream jreTar) throws IOException {
        TarArchiveEntry entry = jreTar.getNextEntry();
        if (entry == null) {
            throw new GradleException(task.getJDKArchive().get().getAsFile() + " is empty");
        }

        int idx = entry.getName().indexOf('/');
        if (idx < 0) {
            throw new GradleException("Invalid first entry: " + entry.getName());
        }

        String prefix = entry.getName().substring(0, idx + 1);

        do {
            if (!entry.getName().startsWith(prefix)) {
                throw new GradleException("Invalid directory entry: " + entry.getName());
            }

            String relativeName = entry.getName().substring(prefix.length());
            if (relativeName.startsWith("jmods/")
                || relativeName.startsWith("include/")
                || relativeName.startsWith("man/")
                || relativeName.startsWith("demo/")
                || relativeName.equals("lib/src.zip")) {
                LOGGER.info("Skip JDK entry: {}", entry.getName());
                continue;
            }

            String newName = jbrPrefix + relativeName;

            LOGGER.info("Copying {}/{} to {}", task.getJDKArchive().get().getAsFile().getName(), entry.getName(), newName);
            entry.setName(newName);
            tarOutput.putArchiveEntry(entry);
            buffer.copy(jreTar, tarOutput);
            tarOutput.closeArchiveEntry();
        } while ((entry = jreTar.getNextEntry()) != null);
    }

    public void doTransform() throws Throwable {
        String prefix;
        {
            TarArchiveEntry it = tarInput.getNextEntry();
            if (it == null || !it.isDirectory()) {
                throw new GradleException("Invalid directory entry: ${it.name}");
            }
            prefix = it.getName();
        }

        LOGGER.lifecycle("Processing {}", prefix);

        var jbrPrefix = prefix + "jbr/";

        Map<String, FileTransformer> transformers = new HashMap<>();
        getTransformers().forEach((path, transformer) -> transformers.put(prefix + path, transformer));

        boolean processedJbr = false;

        TarArchiveEntry entry;
        while ((entry = tarInput.getNextEntry()) != null) {
            String path = entry.getName();

            if (path.startsWith(jbrPrefix)) {
                if (path.equals(jbrPrefix)) {
                    processedJbr = true;
                    if (task.getJDKArchive().isPresent()) {
                        LOGGER.lifecycle("Copying JRE from {}", task.getJDKArchive().get());
                        try (var jreTar = new TarArchiveInputStream(new GZIPInputStream(Files.newInputStream(task.getJDKArchive().get().getAsFile().toPath())))) {
                            copyJRE(jbrPrefix, jreTar);
                        }
                    } else {
                        LOGGER.warn("No JRE provided");
                    }
                } else {
                    LOGGER.info("Skip JBR entry: {}", path);
                }
            } else if (transformers.remove(path) instanceof FileTransformer transformer) {
                if (transformer instanceof FileTransformer.Optional optional) {
                    transformer = optional.delegate();
                }
                switch (transformer) {
                    case FileTransformer.Replace replace -> {
                        LOGGER.lifecycle("TRANSFORM: Replace {}", entry.getName());

                        String newName = replace.targetPath() == null
                                ? entry.getName()
                                : prefix + replace.targetPath();

                        var newEntry = Utils.copyTarEntry(entry, newName, replace.replacement().length);
                        tarOutput.putArchiveEntry(newEntry);
                        tarOutput.write(replace.replacement());
                        tarOutput.closeArchiveEntry();
                    }
                    case FileTransformer.FilterOut ignored -> {
                        LOGGER.lifecycle("TRANSFORM: Filter out {}", entry.getName());
                    }
                    case FileTransformer.Transform transform -> {
                        LOGGER.lifecycle("TRANSFORM: Transform {}", path);
                        byte[] result = transform.action().apply(tarInput.readAllBytes());
                        tarOutput.putArchiveEntry(Utils.copyTarEntry(entry, result.length));
                        tarOutput.write(result);
                        tarOutput.closeArchiveEntry();
                    }
                    case FileTransformer.Optional ignored -> throw new AssertionError("unreachable");
                }
            } else if (entry.isSymbolicLink()) {
                LOGGER.info("Copying symbolic link {} -> {}", path, entry.getLinkName());
                tarOutput.putArchiveEntry(entry);
                tarOutput.closeArchiveEntry();
            } else {
                LOGGER.info("Copying {}", path);
                tarOutput.putArchiveEntry(entry);
                buffer.copy(tarInput, tarOutput);
                tarOutput.closeArchiveEntry();
            }
        }

        for (var additionalFile : additionalFiles.entrySet()) {
            String name = prefix + additionalFile.getKey();
            byte[] bytes = additionalFile.getValue();
            LOGGER.lifecycle("ADD: {}", name);

            TarArchiveEntry newEntry = new TarArchiveEntry(name);
            newEntry.setSize(bytes.length);
            newEntry.setMode(0755);
            newEntry.setModTime(System.currentTimeMillis());

            tarOutput.putArchiveEntry(newEntry);
            tarOutput.write(bytes);
            tarOutput.closeArchiveEntry();
        }

        if (!transformers.isEmpty() && !transformers.values().stream().allMatch(FileTransformer::optional)) {
            throw new GradleException("These files were not found: " + transformers.entrySet());
        }

        if (!processedJbr) {
            throw new GradleException("No JBR found");
        }

        tarOutput.finish();
        tarOutput.close();
        helper.unregister(tarOutput);
        helper.unregister(tarFileStream);

        Utils.gzip(tempTarFile, targetFile, 6);
        Files.deleteIfExists(tempTarFile);
    }

    @Override
    public void close() throws Exception {
        helper.close();
    }
}
