package com.searchhook;

import org.benf.cfr.reader.api.CfrDriver;
import org.benf.cfr.reader.api.OutputSinkFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

public final class SourceCodeService {
    private final Map<String, String> cache = new HashMap<String, String>();

    public String loadSource(Path root, SearchScanner.Finding finding) {
        String cacheKey = root.toAbsolutePath().normalize() + "::" + finding.getLocation();
        if (cache.containsKey(cacheKey)) {
            return cache.get(cacheKey);
        }

        String content;
        try {
            if (finding.getSourceType().startsWith("java-source:")) {
                content = loadJavaSource(root, finding);
            } else if (finding.getSourceType().startsWith("jar-bytecode:")) {
                content = loadJarDecompiledSource(root, finding);
            } else {
                content = "暂不支持该来源类型的源码展示：\n" + finding.getSourceType();
            }
        } catch (Exception ex) {
            content = "源码加载失败：\n" + ex.getMessage();
        }

        cache.put(cacheKey, content);
        return content;
    }

    private String loadJavaSource(Path root, SearchScanner.Finding finding) throws IOException {
        Path sourceFile = root.resolve(finding.getLocation()).normalize();
        if (!Files.exists(sourceFile)) {
            return "未找到源码文件：\n" + sourceFile;
        }
        byte[] bytes = Files.readAllBytes(sourceFile);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private String loadJarDecompiledSource(Path root, SearchScanner.Finding finding) throws IOException {
        String location = finding.getLocation();
        int separator = location.indexOf("!/");
        if (separator < 0) {
            return "无法解析 JAR 位置：\n" + location;
        }

        String jarRelativePath = location.substring(0, separator);
        String classEntryPath = location.substring(separator + 2);
        Path jarPath = root.resolve(jarRelativePath).normalize();
        if (!Files.exists(jarPath)) {
            return "未找到 JAR 文件：\n" + jarPath;
        }

        Path tempDir = Files.createTempDirectory("searchhook-decompile-");
        try {
            Path extractedClass = extractClassEntry(jarPath, classEntryPath, tempDir);
            if (extractedClass == null) {
                return "未在 JAR 中找到类文件：\n" + classEntryPath;
            }
            return decompileClassFile(extractedClass);
        } finally {
            deleteDirectoryQuietly(tempDir);
        }
    }

    private Path extractClassEntry(Path jarPath, String classEntryPath, Path tempDir) throws IOException {
        JarFile jarFile = new JarFile(jarPath.toFile());
        try {
            JarEntry entry = jarFile.getJarEntry(classEntryPath);
            if (entry == null) {
                return null;
            }

            Path outputFile = tempDir.resolve(classEntryPath);
            if (outputFile.getParent() != null) {
                Files.createDirectories(outputFile.getParent());
            }

            InputStream inputStream = jarFile.getInputStream(entry);
            try {
                Files.copy(inputStream, outputFile);
            } finally {
                inputStream.close();
            }
            return outputFile;
        } finally {
            jarFile.close();
        }
    }

    private String decompileClassFile(Path classFile) {
        final List<String> javaOutput = new ArrayList<String>();
        OutputSinkFactory sinkFactory = new OutputSinkFactory() {
            @Override
            public List<SinkClass> getSupportedSinks(SinkType sinkType, Collection<SinkClass> available) {
                if (sinkType == SinkType.JAVA && available.contains(SinkClass.STRING)) {
                    return Collections.singletonList(SinkClass.STRING);
                }
                return Collections.emptyList();
            }

            @Override
            public <T> Sink<T> getSink(SinkType sinkType, SinkClass sinkClass) {
                return new Sink<T>() {
                    @Override
                    public void write(T sinkable) {
                        if (sinkType == SinkType.JAVA && sinkClass == SinkClass.STRING) {
                            javaOutput.add(String.valueOf(sinkable));
                        }
                    }
                };
            }
        };

        Map<String, String> options = new HashMap<String, String>();
        options.put("showversion", "false");
        options.put("hideutf", "true");

        CfrDriver driver = new CfrDriver.Builder()
                .withOutputSink(sinkFactory)
                .withOptions(options)
                .build();
        driver.analyse(Collections.singletonList(classFile.toAbsolutePath().toString()));

        if (javaOutput.isEmpty()) {
            return "反编译完成，但没有返回源码文本。";
        }

        StringBuilder builder = new StringBuilder();
        for (String part : javaOutput) {
            builder.append(part);
            if (!part.endsWith("\n")) {
                builder.append('\n');
            }
        }
        return builder.toString();
    }

    private void deleteDirectoryQuietly(Path directory) {
        try {
            if (!Files.exists(directory)) {
                return;
            }
            Files.walk(directory)
                    .sorted(Comparator.reverseOrder())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                        }
                    });
        } catch (IOException ignored) {
        }
    }
}
