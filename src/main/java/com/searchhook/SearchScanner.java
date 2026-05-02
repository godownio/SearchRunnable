package com.searchhook;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.NameExpr;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

public final class SearchScanner {
    private static final JavaParser JAVA_PARSER = new JavaParser();

    public ScanSummary scan(Path root) throws IOException {
        List<Path> javaFiles = new ArrayList<Path>();
        List<Path> jarFiles = new ArrayList<Path>();

        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                if (name.endsWith(".java")) {
                    javaFiles.add(file);
                } else if (name.endsWith(".jar")) {
                    jarFiles.add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                if (name.equals(".git") || name.equals("target") || name.equals("build") || name.equals(".idea")) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }
        });

        SourceProjectIndex sourceIndex = buildSourceProjectIndex(root, javaFiles);
        List<Finding> findings = new ArrayList<Finding>();
        findings.addAll(scanJavaSources(sourceIndex));
        for (Path jarFile : jarFiles) {
            findings.addAll(scanJarFile(root, jarFile));
        }

        findings.sort(Comparator
                .comparing(Finding::getConfidence)
                .thenComparing(Finding::getLocation, Comparator.reverseOrder())
                .reversed());

        return new ScanSummary(root, javaFiles.size(), jarFiles.size(), findings);
    }

    private SourceProjectIndex buildSourceProjectIndex(Path root, List<Path> javaFiles) {
        SourceProjectIndex index = new SourceProjectIndex();
        for (Path javaFile : javaFiles) {
            try {
                ParseResult<CompilationUnit> result = JAVA_PARSER.parse(javaFile);
                if (!result.getResult().isPresent()) {
                    continue;
                }

                CompilationUnit cu = result.getResult().get();
                String pkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
                String location = root.relativize(javaFile).toString();
                for (ClassOrInterfaceDeclaration declaration : cu.findAll(ClassOrInterfaceDeclaration.class)) {
                    if (declaration.isInterface() || declaration.isNestedType()) {
                        continue;
                    }

                    Map<String, MethodDeclaration> methodMap = new LinkedHashMap<String, MethodDeclaration>();
                    for (MethodDeclaration method : declaration.getMethods()) {
                        methodMap.put(methodKey(method), method);
                    }

                    Map<String, String> fieldTypes = new LinkedHashMap<String, String>();
                    for (FieldDeclaration field : declaration.getFields()) {
                        for (VariableDeclarator variable : field.getVariables()) {
                            fieldTypes.put(variable.getNameAsString(), variable.getType().asString());
                        }
                    }

                    String className = pkg.isEmpty()
                            ? declaration.getNameAsString()
                            : pkg + "." + declaration.getNameAsString();
                    String superName = declaration.getExtendedTypes().isEmpty()
                            ? null
                            : declaration.getExtendedTypes(0).getNameAsString();
                    List<String> interfaces = declaration.getImplementedTypes().stream()
                            .map(type -> type.getNameAsString())
                            .collect(Collectors.toList());

                    index.add(new SourceClassModel(
                            className,
                            declaration.getNameAsString(),
                            pkg,
                            superName,
                            interfaces,
                            location,
                            fieldTypes,
                            methodMap
                    ));
                }
            } catch (Exception ignored) {
            }
        }
        return index;
    }

    private List<Finding> scanJavaSources(SourceProjectIndex index) {
        List<Finding> findings = new ArrayList<Finding>();
        for (SourceClassModel classModel : index.getClasses()) {
            List<MethodDeclaration> runMethods = new ArrayList<MethodDeclaration>();
            for (MethodDeclaration method : classModel.getMethods().values()) {
                if (method.getNameAsString().equals("run")
                        && method.getParameters().isEmpty()
                        && method.getType().isVoidType()) {
                    runMethods.add(method);
                }
            }
            if (runMethods.isEmpty()) {
                continue;
            }

            boolean runnableLike = isRunnableLike(classModel, index, new HashSet<String>());
            if (!runnableLike) {
                continue;
            }
            for (MethodDeclaration runMethod : runMethods) {
                AnalysisResult analysisResult = detectDangerousPatterns(index, classModel, runMethod);
                if (analysisResult.getHits().isEmpty()) {
                    continue;
                }

                findings.add(new Finding(
                        confidenceOf(analysisResult.getHits()),
                        classModel.getClassName(),
                        classModel.getLocation(),
                        "java-source:runnable",
                        analysisResult.getHits(),
                        analysisResult.getCallChains()
                ));
            }
        }
        return findings;
    }

    private boolean isRunnableLike(SourceClassModel classModel, SourceProjectIndex index, Set<String> visiting) {
        if (classModel == null || !visiting.add(classModel.getClassName())) {
            return false;
        }
        if (classModel.getSimpleName().endsWith("Runnable")) {
            return true;
        }
        for (String iface : classModel.getInterfaces()) {
            if ("Runnable".equals(iface) || iface.endsWith("Runnable")) {
                return true;
            }
            SourceClassModel resolved = resolveSourceClass(index, classModel, iface);
            if (resolved != null && isRunnableLike(resolved, index, visiting)) {
                return true;
            }
        }
        return isRunnableLike(resolveSourceClass(index, classModel, classModel.getSuperName()), index, visiting);
    }

    private AnalysisResult detectDangerousPatterns(SourceProjectIndex index, SourceClassModel entryClass, MethodDeclaration entryMethod) {
        Set<String> hits = new LinkedHashSet<String>();
        Set<String> callChains = new LinkedHashSet<String>();
        Deque<SourceTraceNode> queue = new ArrayDeque<SourceTraceNode>();
        Set<String> visitedMethods = new HashSet<String>();
        queue.add(new SourceTraceNode(new SourceMethodRef(entryClass.getClassName(), methodKey(entryMethod)), null));

        while (!queue.isEmpty()) {
            SourceTraceNode currentNode = queue.removeFirst();
            SourceMethodRef currentRef = currentNode.getMethodRef();
            if (!visitedMethods.add(currentRef.toKey())) {
                continue;
            }

            SourceClassModel currentClass = index.findByClassName(currentRef.getOwnerClassName());
            if (currentClass == null) {
                continue;
            }
            MethodDeclaration current = currentClass.getMethods().get(currentRef.getMethodKey());
            if (current == null) {
                continue;
            }

            Set<String> currentHits = collectMethodSinks(currentClass, current);
            if (!currentHits.isEmpty()) {
                hits.addAll(currentHits);
                callChains.add(buildSourceCallChain(index, currentNode, currentHits));
            }

            for (MethodCallExpr call : current.findAll(MethodCallExpr.class)) {
                if (!isLocalDispatchCall(call)) {
                    continue;
                }
                SourceMethodRef target = resolveSourceMethodTarget(index, currentClass, call);
                if (target != null) {
                    queue.add(new SourceTraceNode(target, currentNode));
                }
            }
        }

        return new AnalysisResult(hits, new ArrayList<String>(callChains));
    }

    private boolean isLocalDispatchCall(MethodCallExpr call) {
        if (!call.getScope().isPresent()) {
            return true;
        }
        String scope = call.getScope().get().toString();
        return "this".equals(scope) || "super".equals(scope);
    }

    private SourceMethodRef resolveSourceMethodTarget(SourceProjectIndex index, SourceClassModel currentClass, MethodCallExpr call) {
        String methodKey = call.getNameAsString() + "#" + call.getArguments().size();
        if (call.getScope().isPresent() && "super".equals(call.getScope().get().toString())) {
            SourceClassModel superClass = resolveSourceClass(index, currentClass, currentClass.getSuperName());
            return resolveSourceMethodInHierarchy(index, superClass, methodKey, new HashSet<String>());
        }
        return resolveSourceMethodInHierarchy(index, currentClass, methodKey, new HashSet<String>());
    }

    private SourceMethodRef resolveSourceMethodInHierarchy(SourceProjectIndex index,
                                                           SourceClassModel classModel,
                                                           String methodKey,
                                                           Set<String> visiting) {
        if (classModel == null || !visiting.add(classModel.getClassName())) {
            return null;
        }
        if (classModel.getMethods().containsKey(methodKey)) {
            return new SourceMethodRef(classModel.getClassName(), methodKey);
        }
        SourceMethodRef fromSuper = resolveSourceMethodInHierarchy(
                index,
                resolveSourceClass(index, classModel, classModel.getSuperName()),
                methodKey,
                visiting
        );
        if (fromSuper != null) {
            return fromSuper;
        }
        for (String iface : classModel.getInterfaces()) {
            SourceMethodRef fromInterface = resolveSourceMethodInHierarchy(
                    index,
                    resolveSourceClass(index, classModel, iface),
                    methodKey,
                    visiting
            );
            if (fromInterface != null) {
                return fromInterface;
            }
        }
        return null;
    }

    private SourceClassModel resolveSourceClass(SourceProjectIndex index, SourceClassModel context, String rawName) {
        if (rawName == null || rawName.trim().isEmpty()) {
            return null;
        }
        SourceClassModel direct = index.findByClassName(rawName);
        if (direct != null) {
            return direct;
        }
        if (context != null && context.getPackageName() != null && !context.getPackageName().isEmpty()) {
            SourceClassModel samePackage = index.findByClassName(context.getPackageName() + "." + rawName);
            if (samePackage != null) {
                return samePackage;
            }
        }
        return index.findUniqueBySimpleName(rawName);
    }

    private String methodKey(MethodDeclaration method) {
        return method.getNameAsString() + "#" + method.getParameters().size();
    }

    private Set<String> collectMethodSinks(SourceClassModel classModel, MethodDeclaration method) {
        Set<String> hits = new LinkedHashSet<String>();
        SourceTypeContext typeContext = buildSourceTypeContext(classModel, method);
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            String scope = call.getScope().map(Object::toString).orElse("");
            String scopeType = call.getScope().isPresent() ? resolveExpressionType(typeContext, call.getScope().get()) : "";
            String normalized = (scope + "." + name).toLowerCase(Locale.ROOT);

            if (name.equals("invoke") && isType(scopeType, "Method")) {
                hits.add("reflection:Method.invoke");
            }
            if ((name.equals("invokeExact") || name.equals("invokeWithArguments")) && isType(scopeType, "MethodHandle")) {
                hits.add("reflection:MethodHandle.invoke");
            }
            if (name.equals("newInstance") && (isType(scopeType, "Class") || isType(scopeType, "Constructor"))) {
                hits.add("reflection:newInstance");
            }
            if (name.equals("forName") && isStaticOwner(scope, "Class")) {
                hits.add("classloading:Class.forName");
            }
            if ((normalized.contains("runtime.getruntime.exec"))
                    || (name.equals("exec") && isType(scopeType, "Runtime"))) {
                hits.add("process:Runtime.exec");
            }
            if (name.equals("start") && isType(scopeType, "ProcessBuilder")) {
                hits.add("process:ProcessBuilder.start");
            }
            if ((name.equals("makeAccessible") || name.equals("setAccessible")) && isAccessibleObjectType(scopeType)) {
                hits.add("reflection:accessible-bypass");
            }
            if (name.equals("lookup") && isStaticOwner(scope, "MethodHandles")) {
                hits.add("reflection:MethodHandles.lookup");
            }
            if (name.equals("newInstance") && isType(scopeType, "Constructor")) {
                hits.add("reflection:Constructor.newInstance");
            }
            if ((name.equals("load") || name.equals("loadLibrary")) && isStaticOwner(scope, "System")) {
                hits.add("native:System.load");
            }
            if (name.equals("eval") && isScriptEngineType(scopeType)) {
                hits.add("script:dynamic-eval");
            }
            if (name.equals("eval") && isType(scopeType, "JShell")) {
                hits.add("script:jshell");
            }
            if (isStaticOwner(scope, "Files")
                    && (name.equals("write") || name.equals("delete") || name.equals("move") || name.equals("copy"))) {
                hits.add("fs:Files.mutate");
            }
            if (name.equals("write")
                    && (isType(scopeType, "FileOutputStream")
                    || isType(scopeType, "FileWriter")
                    || isType(scopeType, "RandomAccessFile"))) {
                hits.add("fs:write");
            }
            if ((name.equals("openStream") && isType(scopeType, "URL"))
                    || (name.equals("openConnection") && isType(scopeType, "URL"))
                    || (name.equals("connect") && isType(scopeType, "URLConnection"))
                    || (name.equals("send") && isType(scopeType, "HttpClient"))
                    || (name.equals("newCall") && isType(scopeType, "OkHttpClient"))
                    || (name.equals("execute") && (isType(scopeType, "HttpClient") || isType(scopeType, "CloseableHttpClient")))
                    || (isRestTemplateRequest(name, scopeType))) {
                hits.add("ssrf:request");
            }
            if ((name.equals("lookup") && isJndiContextType(scopeType))
                    || (name.equals("doLookup") && isStaticOwner(scope, "InitialContext"))) {
                hits.add("jndi:lookup");
            }
            if ((name.equals("lookup") && isStaticOwner(scope, "Naming"))
                    || (name.equals("lookup") && isRmiRegistryType(scopeType))) {
                hits.add("rmi:lookup");
            }
            if ((name.equals("connect") || name.equals("newJMXConnector"))
                    && isStaticOwner(scope, "JMXConnectorFactory")) {
                hits.add("jmx:connect");
            }
            if ((name.equals("getConnection") && (isStaticOwner(scope, "DriverManager") || isDataSourceType(scopeType)))
                    || (isJdbcExecuteMethod(name) && isJdbcStatementType(scopeType))) {
                hits.add("jdbc:execute");
            }
            if (name.equals("readObject") && isJavaDeserializerType(scopeType)) {
                hits.add("deser:java-native");
            }
            if (name.equals("readObject") && isType(scopeType, "XMLDecoder")) {
                hits.add("deser:xml-decoder");
            }
            if ((name.equals("load") || name.equals("loadAs") || name.equals("loadAll")) && isYamlType(scopeType)) {
                hits.add("deser:yaml");
            }
            if (name.equals("fromXML") && isXStreamType(scopeType)) {
                hits.add("deser:xstream");
            }
            if (name.equals("readObject") && isHessianType(scopeType)) {
                hits.add("deser:hessian");
            }
            if (name.equals("getValue") && isExpressionType(scopeType)) {
                hits.add("spel:evaluate");
            }
            if (name.equals("getValue") && isStaticOwner(scope, "Ognl")) {
                hits.add("ognl:evaluate");
            }
            if ((name.equals("eval") || name.equals("executeExpression")) && isStaticOwner(scope, "MVEL")) {
                hits.add("mvel:evaluate");
            }
            if (name.equals("evaluate") && isJexlExpressionType(scopeType)) {
                hits.add("jexl:evaluate");
            }
            if (name.equals("eval") && isType(scopeType, "Interpreter")) {
                hits.add("beanshell:evaluate");
            }
            if (name.equals("evaluate") && isGroovyShellType(scopeType)) {
                hits.add("groovy:evaluate");
            }
            if (name.equals("parseClass") && isGroovyClassLoaderType(scopeType)) {
                hits.add("groovy:parse-class");
            }
            if (isXmlParseMethod(name, scopeType)) {
                hits.add("xxe:parse");
            }
            if (isTemplateExecutionMethod(name, scopeType, scope)) {
                hits.add("template:execute");
            }
            if (name.equals("defineClass") && isClassLoaderType(scopeType)) {
                hits.add("classloading:defineClass");
            }
            if (name.equals("loadClass") && isClassLoaderType(scopeType)) {
                hits.add("classloading:loadClass");
            }
        }
        return hits;
    }

    private boolean isInnerClassName(String className) {
        return className != null && className.contains("$");
    }

    private List<Finding> scanJarFile(Path root, Path jarPath) {
        try (JarFile jarFile = new JarFile(jarPath.toFile())) {
            Map<String, JarClassModel> classes = new HashMap<String, JarClassModel>();
            for (JarEntry entry : Collections.list(jarFile.entries())) {
                if (!entry.isDirectory() && entry.getName().endsWith(".class")) {
                    JarClassModel classModel = readJarClassModel(jarFile, entry);
                    if (classModel != null) {
                        classes.put(classModel.getClassName(), classModel);
                    }
                }
            }

            List<Finding> findings = new ArrayList<Finding>();
            for (Map.Entry<String, JarClassModel> classEntry : classes.entrySet()) {
                String className = classEntry.getKey();
                if (isInnerClassName(className)) {
                    continue;
                }
                boolean runnableLike = isRunnableLike(className, classes, new HashSet<String>());
                if (!runnableLike) {
                    continue;
                }
                AnalysisResult analysisResult = detectBytecodeSinks(classes, className, "run", "()V");
                if (!analysisResult.getHits().isEmpty()) {
                    findings.add(new Finding(
                            confidenceOf(analysisResult.getHits()),
                            className.replace('/', '.'),
                            root.relativize(jarPath).toString() + "!/" + className + ".class",
                            "jar-bytecode:runnable",
                            analysisResult.getHits(),
                            analysisResult.getCallChains()
                    ));
                }
            }
            return findings;
        } catch (Exception ignored) {
            return Collections.emptyList();
        }
    }

    private JarClassModel readJarClassModel(JarFile jarFile, JarEntry entry) {
        try (InputStream inputStream = jarFile.getInputStream(entry)) {
            byte[] bytes = readAllBytes(inputStream);
            ClassReader reader = new ClassReader(bytes);
            BytecodeStructureCollector collector = new BytecodeStructureCollector();
            reader.accept(collector, 0);
            return collector.toClassModel();
        } catch (IOException ignored) {
            return null;
        }
    }

    private byte[] readAllBytes(InputStream inputStream) throws IOException {
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = inputStream.read(buffer)) != -1) {
            outputStream.write(buffer, 0, read);
        }
        return outputStream.toByteArray();
    }

    private boolean isRunnableLike(String className, Map<String, JarClassModel> classMap, Set<String> visiting) {
        if (className == null || !visiting.add(className)) {
            return false;
        }
        if ("java/lang/Runnable".equals(className) || className.endsWith("Runnable")) {
            return true;
        }
        JarClassModel classModel = classMap.get(className);
        if (classModel == null) {
            return false;
        }
        for (String iface : classModel.getInterfaces()) {
            if ("java/lang/Runnable".equals(iface) || iface.endsWith("Runnable")) {
                return true;
            }
            if (isRunnableLike(iface, classMap, visiting)) {
                return true;
            }
        }
        return isRunnableLike(classModel.getSuperName(), classMap, visiting);
    }

    private AnalysisResult detectBytecodeSinks(Map<String, JarClassModel> classes, String entryOwner, String entryName, String entryDesc) {
        Set<String> hits = new LinkedHashSet<String>();
        Set<String> callChains = new LinkedHashSet<String>();
        Deque<BytecodeTraceNode> queue = new ArrayDeque<BytecodeTraceNode>();
        Set<String> visited = new HashSet<String>();
        BytecodeMethodRef entryPoint = resolveBytecodeMethod(classes, entryOwner, entryName, entryDesc, new HashSet<String>());
        if (entryPoint != null) {
            queue.add(new BytecodeTraceNode(entryPoint, null));
        }

        while (!queue.isEmpty()) {
            BytecodeTraceNode traceNode = queue.removeFirst();
            BytecodeMethodRef methodRef = traceNode.getMethodRef();
            if (!visited.add(methodRef.toKey())) {
                continue;
            }

            JarClassModel classModel = classes.get(methodRef.getOwner());
            if (classModel == null) {
                continue;
            }
            MethodModel model = classModel.getMethods().get(methodRef.getMethodKey());
            if (model == null) {
                continue;
            }

            if (!model.getHits().isEmpty()) {
                hits.addAll(model.getHits());
                callChains.add(buildBytecodeCallChain(traceNode, model.getHits()));
            }
            for (MethodRef ref : model.getMethodCalls()) {
                BytecodeMethodRef next = resolveBytecodeMethod(
                        classes,
                        ref.getOwner(),
                        ref.getName(),
                        ref.getDescriptor(),
                        new HashSet<String>()
                );
                if (next != null) {
                    queue.add(new BytecodeTraceNode(next, traceNode));
                }
            }
        }

        return new AnalysisResult(hits, new ArrayList<String>(callChains));
    }

    private String buildSourceCallChain(SourceProjectIndex index, SourceTraceNode traceNode, Set<String> hits) {
        List<String> path = new ArrayList<String>();
        SourceTraceNode current = traceNode;
        while (current != null) {
            SourceClassModel classModel = index.findByClassName(current.getMethodRef().getOwnerClassName());
            String methodName = methodNameFromKey(current.getMethodRef().getMethodKey());
            String className = classModel == null ? current.getMethodRef().getOwnerClassName() : classModel.getClassName();
            path.add(className + "." + methodName + "()");
            current = current.getParent();
        }
        Collections.reverse(path);
        return String.join(" -> ", path) + " -> [" + joinSorted(hits) + "]";
    }

    private String buildBytecodeCallChain(BytecodeTraceNode traceNode, Set<String> hits) {
        List<String> path = new ArrayList<String>();
        BytecodeTraceNode current = traceNode;
        while (current != null) {
            String methodName = methodNameFromBytecodeKey(current.getMethodRef().getMethodKey());
            path.add(current.getMethodRef().getOwner().replace('/', '.') + "." + methodName + "()");
            current = current.getParent();
        }
        Collections.reverse(path);
        return String.join(" -> ", path) + " -> [" + joinSorted(hits) + "]";
    }

    private String methodNameFromKey(String methodKey) {
        int index = methodKey.indexOf('#');
        return index >= 0 ? methodKey.substring(0, index) : methodKey;
    }

    private String methodNameFromBytecodeKey(String methodKey) {
        int index = methodKey.indexOf('(');
        return index >= 0 ? methodKey.substring(0, index) : methodKey;
    }

    private String joinSorted(Set<String> values) {
        List<String> sorted = new ArrayList<String>(values);
        Collections.sort(sorted);
        return String.join(", ", sorted);
    }

    private BytecodeMethodRef resolveBytecodeMethod(Map<String, JarClassModel> classes,
                                                    String owner,
                                                    String name,
                                                    String descriptor,
                                                    Set<String> visiting) {
        if (owner == null || !visiting.add(owner)) {
            return null;
        }
        JarClassModel classModel = classes.get(owner);
        if (classModel == null) {
            return null;
        }

        String methodKey = name + descriptor;
        if (classModel.getMethods().containsKey(methodKey)) {
            return new BytecodeMethodRef(owner, methodKey);
        }

        BytecodeMethodRef fromSuper = resolveBytecodeMethod(classes, classModel.getSuperName(), name, descriptor, visiting);
        if (fromSuper != null) {
            return fromSuper;
        }
        for (String iface : classModel.getInterfaces()) {
            BytecodeMethodRef fromInterface = resolveBytecodeMethod(classes, iface, name, descriptor, visiting);
            if (fromInterface != null) {
                return fromInterface;
            }
        }
        return null;
    }

    private SourceTypeContext buildSourceTypeContext(SourceClassModel classModel, MethodDeclaration method) {
        Map<String, String> variableTypes = new LinkedHashMap<String, String>(classModel.getFieldTypes());
        for (Parameter parameter : method.getParameters()) {
            variableTypes.put(parameter.getNameAsString(), parameter.getType().asString());
        }
        for (VariableDeclarator variable : method.findAll(VariableDeclarator.class)) {
            variableTypes.put(variable.getNameAsString(), variable.getType().asString());
        }
        return new SourceTypeContext(variableTypes);
    }

    private String resolveExpressionType(SourceTypeContext context, Expression expression) {
        if (expression == null) {
            return "";
        }
        if (expression.isNameExpr()) {
            return normalizeTypeName(context.getVariableTypes().get(expression.asNameExpr().getNameAsString()));
        }
        if (expression.isFieldAccessExpr()) {
            FieldAccessExpr fieldAccess = expression.asFieldAccessExpr();
            if (fieldAccess.getScope().isThisExpr()) {
                return normalizeTypeName(context.getVariableTypes().get(fieldAccess.getNameAsString()));
            }
            return resolveExpressionType(context, fieldAccess.getScope());
        }
        if (expression.isMethodCallExpr()) {
            MethodCallExpr call = expression.asMethodCallExpr();
            String methodName = call.getNameAsString();
            if ("getRuntime".equals(methodName)) {
                return "Runtime";
            }
            if ("getMethod".equals(methodName) || "getDeclaredMethod".equals(methodName)) {
                return "Method";
            }
            if ("getConstructor".equals(methodName) || "getDeclaredConstructor".equals(methodName)) {
                return "Constructor";
            }
            if ("getField".equals(methodName) || "getDeclaredField".equals(methodName)) {
                return "Field";
            }
            if ("forName".equals(methodName)) {
                return "Class";
            }
            if ("openConnection".equals(methodName)) {
                return "URLConnection";
            }
            if ("getConnection".equals(methodName)) {
                return "Connection";
            }
            if ("createStatement".equals(methodName)) {
                return "Statement";
            }
            if ("prepareStatement".equals(methodName)) {
                return "PreparedStatement";
            }
            if ("prepareCall".equals(methodName)) {
                return "CallableStatement";
            }
            if ("parseExpression".equals(methodName)) {
                return "Expression";
            }
            if ("getRegistry".equals(methodName)) {
                return "Registry";
            }
            return "";
        }
        if (expression.isObjectCreationExpr()) {
            ObjectCreationExpr created = expression.asObjectCreationExpr();
            return normalizeTypeName(created.getType().asString());
        }
        if (expression.isClassExpr()) {
            return "Class";
        }
        if (expression.isCastExpr()) {
            CastExpr castExpr = expression.asCastExpr();
            return normalizeTypeName(castExpr.getType().asString());
        }
        if (expression.isThisExpr()) {
            return "this";
        }
        return "";
    }

    private String normalizeTypeName(String rawType) {
        if (rawType == null) {
            return "";
        }
        String type = rawType.trim();
        int genericStart = type.indexOf('<');
        if (genericStart >= 0) {
            type = type.substring(0, genericStart);
        }
        int packageIndex = type.lastIndexOf('.');
        if (packageIndex >= 0) {
            type = type.substring(packageIndex + 1);
        }
        return type;
    }

    private boolean isType(String actualType, String expectedSimpleName) {
        return expectedSimpleName.equals(normalizeTypeName(actualType));
    }

    private boolean isAccessibleObjectType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "Method".equals(type)
                || "Field".equals(type)
                || "Constructor".equals(type)
                || "AccessibleObject".equals(type);
    }

    private boolean isScriptEngineType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "ScriptEngine".equals(type) || type.endsWith("ScriptEngine");
    }

    private boolean isJndiContextType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "Context".equals(type) || "InitialContext".equals(type) || type.endsWith("Context");
    }

    private boolean isRmiRegistryType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "Registry".equals(type) || type.endsWith("Registry");
    }

    private boolean isDataSourceType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "DataSource".equals(type) || type.endsWith("DataSource");
    }

    private boolean isJdbcStatementType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "Statement".equals(type)
                || "PreparedStatement".equals(type)
                || "CallableStatement".equals(type);
    }

    private boolean isJdbcExecuteMethod(String methodName) {
        return "execute".equals(methodName)
                || "executeQuery".equals(methodName)
                || "executeUpdate".equals(methodName)
                || "executeLargeUpdate".equals(methodName)
                || "executeBatch".equals(methodName)
                || "addBatch".equals(methodName);
    }

    private boolean isRestTemplateRequest(String methodName, String scopeType) {
        if (!isType(scopeType, "RestTemplate")) {
            return false;
        }
        return "getForObject".equals(methodName)
                || "getForEntity".equals(methodName)
                || "postForObject".equals(methodName)
                || "postForEntity".equals(methodName)
                || "exchange".equals(methodName)
                || "execute".equals(methodName);
    }

    private boolean isJavaDeserializerType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "ObjectInputStream".equals(type);
    }

    private boolean isYamlType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "Yaml".equals(type);
    }

    private boolean isXStreamType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "XStream".equals(type);
    }

    private boolean isHessianType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "HessianInput".equals(type) || "Hessian2Input".equals(type);
    }

    private boolean isExpressionType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "Expression".equals(type) || type.endsWith("Expression");
    }

    private boolean isJexlExpressionType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "JexlExpression".equals(type) || type.endsWith("JexlExpression");
    }

    private boolean isGroovyShellType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "GroovyShell".equals(type);
    }

    private boolean isGroovyClassLoaderType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "GroovyClassLoader".equals(type);
    }

    private boolean isXmlParseMethod(String methodName, String scopeType) {
        return (("parse".equals(methodName) || "read".equals(methodName) || "build".equals(methodName))
                && isXmlParserType(scopeType))
                || (isType(scopeType, "XMLInputFactory")
                && ("createXMLStreamReader".equals(methodName) || "createXMLEventReader".equals(methodName)));
    }

    private boolean isXmlParserType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "DocumentBuilder".equals(type)
                || "SAXParser".equals(type)
                || "SAXReader".equals(type)
                || "SAXBuilder".equals(type)
                || "XMLReader".equals(type)
                || "Unmarshaller".equals(type);
    }

    private boolean isTemplateExecutionMethod(String methodName, String scopeType, String scope) {
        return ("process".equals(methodName) && isTemplateType(scopeType))
                || ("merge".equals(methodName) && isVelocityTemplateType(scopeType))
                || ("evaluate".equals(methodName) && (isTemplateType(scopeType) || isStaticOwner(scope, "Velocity")));
    }

    private boolean isTemplateType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "Template".equals(type)
                || "PebbleTemplate".equals(type)
                || "Mustache".equals(type)
                || "TemplateEngine".equals(type);
    }

    private boolean isVelocityTemplateType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "Template".equals(type) || "VelocityEngine".equals(type);
    }

    private boolean isClassLoaderType(String actualType) {
        String type = normalizeTypeName(actualType);
        return "ClassLoader".equals(type) || type.endsWith("ClassLoader");
    }

    private boolean isStaticOwner(String scope, String expectedSimpleName) {
        if (scope == null) {
            return false;
        }
        String trimmed = scope.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        return trimmed.equals(expectedSimpleName) || trimmed.endsWith("." + expectedSimpleName);
    }

    private int confidenceOf(Set<String> hits) {
        for (String hit : hits) {
            if (hit.equals("reflection:Method.invoke")
                    || hit.equals("reflection:Constructor.newInstance")
                    || hit.equals("process:Runtime.exec")
                    || hit.equals("process:ProcessBuilder.start")
                    || hit.equals("native:System.load")
                    || hit.equals("classloading:defineClass")
                    || hit.equals("jndi:lookup")
                    || hit.startsWith("deser:")
                    || hit.startsWith("spel:")
                    || hit.startsWith("ognl:")
                    || hit.startsWith("mvel:")
                    || hit.startsWith("groovy:")
                    || hit.startsWith("beanshell:")) {
                return 3;
            }
        }
        for (String hit : hits) {
            if (hit.startsWith("reflection:")
                    || hit.startsWith("classloading:")
                    || hit.startsWith("script:")
                    || hit.startsWith("fs:")
                    || hit.startsWith("ssrf:")
                    || hit.startsWith("jdbc:")
                    || hit.startsWith("rmi:")
                    || hit.startsWith("jmx:")
                    || hit.startsWith("jexl:")
                    || hit.startsWith("xxe:")
                    || hit.startsWith("template:")) {
                return 2;
            }
        }
        return 1;
    }

    public static String confidenceText(int confidence) {
        if (confidence >= 3) {
            return "高";
        }
        if (confidence == 2) {
            return "中";
        }
        return "低";
    }

    public static String formatSummary(ScanSummary summary) {
        StringBuilder builder = new StringBuilder();
        builder.append("Scanned root: ").append(summary.getRoot()).append('\n');
        builder.append("Java files: ").append(summary.getJavaFiles()).append('\n');
        builder.append("Jar files: ").append(summary.getJarFiles()).append('\n');
        builder.append("Findings: ").append(summary.getFindings().size()).append('\n').append('\n');

        if (summary.getFindings().isEmpty()) {
            builder.append("No suspicious runnable findings.").append('\n');
            return builder.toString();
        }

        for (Finding finding : summary.getFindings()) {
            List<String> sortedHits = new ArrayList<String>(finding.getHits());
            Collections.sort(sortedHits);
            builder.append(String.format(
                    "[confidence=%s] class=%s source=%s location=%s hits=%s%n",
                    finding.getConfidenceText(),
                    finding.getClassName(),
                    finding.getSourceType(),
                    finding.getLocation(),
                    String.join(", ", sortedHits)
            ));
        }
        return builder.toString();
    }

    public static final class Finding {
        private final int confidence;
        private final String className;
        private final String location;
        private final String sourceType;
        private final Set<String> hits;
        private final List<String> callChains;

        public Finding(int confidence,
                       String className,
                       String location,
                       String sourceType,
                       Set<String> hits,
                       List<String> callChains) {
            this.confidence = confidence;
            this.className = className;
            this.location = location;
            this.sourceType = sourceType;
            this.hits = new LinkedHashSet<String>(hits);
            this.callChains = new ArrayList<String>(callChains);
        }

        public int getConfidence() {
            return confidence;
        }

        public String getConfidenceText() {
            return confidenceText(confidence);
        }

        public String getClassName() {
            return className;
        }

        public String getLocation() {
            return location;
        }

        public String getSourceType() {
            return sourceType;
        }

        public Set<String> getHits() {
            return new LinkedHashSet<String>(hits);
        }

        public String getHitsText() {
            List<String> sortedHits = new ArrayList<String>(hits);
            Collections.sort(sortedHits);
            return String.join(", ", sortedHits);
        }

        public List<String> getCallChains() {
            return new ArrayList<String>(callChains);
        }

        public String getCallChainsText() {
            if (callChains.isEmpty()) {
                return "未生成调用链。";
            }
            return String.join("\n", callChains);
        }
    }

    public static final class ScanSummary {
        private final Path root;
        private final int javaFiles;
        private final int jarFiles;
        private final List<Finding> findings;

        public ScanSummary(Path root, int javaFiles, int jarFiles, List<Finding> findings) {
            this.root = root;
            this.javaFiles = javaFiles;
            this.jarFiles = jarFiles;
            this.findings = new ArrayList<Finding>(findings);
        }

        public Path getRoot() {
            return root;
        }

        public int getJavaFiles() {
            return javaFiles;
        }

        public int getJarFiles() {
            return jarFiles;
        }

        public List<Finding> getFindings() {
            return new ArrayList<Finding>(findings);
        }
    }

    private static final class MethodRef {
        private final String owner;
        private final String name;
        private final String descriptor;

        private MethodRef(String owner, String name, String descriptor) {
            this.owner = owner;
            this.name = name;
            this.descriptor = descriptor;
        }

        private String getOwner() {
            return owner;
        }

        private String getName() {
            return name;
        }

        private String getDescriptor() {
            return descriptor;
        }
    }

    private static final class SourceMethodRef {
        private final String ownerClassName;
        private final String methodKey;

        private SourceMethodRef(String ownerClassName, String methodKey) {
            this.ownerClassName = ownerClassName;
            this.methodKey = methodKey;
        }

        private String getOwnerClassName() {
            return ownerClassName;
        }

        private String getMethodKey() {
            return methodKey;
        }

        private String toKey() {
            return ownerClassName + "#" + methodKey;
        }
    }

    private static final class SourceTraceNode {
        private final SourceMethodRef methodRef;
        private final SourceTraceNode parent;

        private SourceTraceNode(SourceMethodRef methodRef, SourceTraceNode parent) {
            this.methodRef = methodRef;
            this.parent = parent;
        }

        private SourceMethodRef getMethodRef() {
            return methodRef;
        }

        private SourceTraceNode getParent() {
            return parent;
        }
    }

    private static final class BytecodeMethodRef {
        private final String owner;
        private final String methodKey;

        private BytecodeMethodRef(String owner, String methodKey) {
            this.owner = owner;
            this.methodKey = methodKey;
        }

        private String getOwner() {
            return owner;
        }

        private String getMethodKey() {
            return methodKey;
        }

        private String toKey() {
            return owner + "#" + methodKey;
        }
    }

    private static final class BytecodeTraceNode {
        private final BytecodeMethodRef methodRef;
        private final BytecodeTraceNode parent;

        private BytecodeTraceNode(BytecodeMethodRef methodRef, BytecodeTraceNode parent) {
            this.methodRef = methodRef;
            this.parent = parent;
        }

        private BytecodeMethodRef getMethodRef() {
            return methodRef;
        }

        private BytecodeTraceNode getParent() {
            return parent;
        }
    }

    private static final class AnalysisResult {
        private final Set<String> hits;
        private final List<String> callChains;

        private AnalysisResult(Set<String> hits, List<String> callChains) {
            this.hits = new LinkedHashSet<String>(hits);
            this.callChains = new ArrayList<String>(callChains);
        }

        private Set<String> getHits() {
            return hits;
        }

        private List<String> getCallChains() {
            return callChains;
        }
    }

    private static final class MethodModel {
        private final Set<String> hits = new LinkedHashSet<String>();
        private final List<MethodRef> methodCalls = new ArrayList<MethodRef>();

        private Set<String> getHits() {
            return hits;
        }

        private List<MethodRef> getMethodCalls() {
            return methodCalls;
        }
    }

    private static final class BytecodeStructureCollector extends ClassVisitor {
        private final Map<String, MethodModel> methods = new LinkedHashMap<String, MethodModel>();
        private String className;
        private String superName;
        private List<String> interfaces = Collections.emptyList();

        private BytecodeStructureCollector() {
            super(Opcodes.ASM9);
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            this.className = name;
            this.superName = superName;
            if (interfaces == null || interfaces.length == 0) {
                this.interfaces = Collections.emptyList();
            } else {
                List<String> values = new ArrayList<String>();
                Collections.addAll(values, interfaces);
                this.interfaces = values;
            }
        }

        @Override
        public MethodVisitor visitMethod(int access, final String name, final String descriptor, String signature, String[] exceptions) {
            final MethodModel model = new MethodModel();
            methods.put(name + descriptor, model);
            return new MethodVisitor(Opcodes.ASM9) {
                @Override
                public void visitMethodInsn(int opcode, String owner, String methodName, String methodDescriptor, boolean isInterface) {
                    model.getMethodCalls().add(new MethodRef(owner, methodName, methodDescriptor));

                    String target = owner + "." + methodName;
                    if (target.equals("java/lang/reflect/Method.invoke")) {
                        model.getHits().add("reflection:Method.invoke");
                    }
                    if (target.equals("java/lang/reflect/Constructor.newInstance")) {
                        model.getHits().add("reflection:Constructor.newInstance");
                    }
                    if (target.equals("java/lang/reflect/AccessibleObject.setAccessible")) {
                        model.getHits().add("reflection:accessible-bypass");
                    }
                    if (target.equals("java/lang/Class.forName")) {
                        model.getHits().add("classloading:Class.forName");
                    }
                    if (target.equals("java/lang/Runtime.exec")) {
                        model.getHits().add("process:Runtime.exec");
                    }
                    if (target.equals("java/lang/ProcessBuilder.start")) {
                        model.getHits().add("process:ProcessBuilder.start");
                    }
                    if (target.equals("java/lang/System.load") || target.equals("java/lang/System.loadLibrary")) {
                        model.getHits().add("native:System.load");
                    }
                    if (owner.equals("java/lang/invoke/MethodHandles") && methodName.equals("lookup")) {
                        model.getHits().add("reflection:MethodHandles.lookup");
                    }
                    if (owner.equals("java/lang/invoke/MethodHandle")
                            && (methodName.equals("invokeExact") || methodName.equals("invokeWithArguments"))) {
                        model.getHits().add("reflection:MethodHandle.invoke");
                    }
                    if (owner.equals("java/nio/file/Files")
                            && (methodName.equals("write")
                            || methodName.equals("delete")
                            || methodName.equals("move")
                            || methodName.equals("copy"))) {
                        model.getHits().add("fs:Files.mutate");
                    }
                    if ((owner.equals("java/net/URL") && (methodName.equals("openStream") || methodName.equals("openConnection")))
                            || (owner.equals("java/net/URLConnection") && methodName.equals("connect"))
                            || (owner.equals("java/net/http/HttpClient") && (methodName.equals("send") || methodName.equals("sendAsync")))
                            || (owner.equals("okhttp3/OkHttpClient") && methodName.equals("newCall"))
                            || (owner.equals("org/apache/http/impl/client/CloseableHttpClient") && methodName.equals("execute"))
                            || (owner.equals("org/springframework/web/client/RestTemplate")
                            && (methodName.equals("getForObject")
                            || methodName.equals("getForEntity")
                            || methodName.equals("postForObject")
                            || methodName.equals("postForEntity")
                            || methodName.equals("exchange")
                            || methodName.equals("execute")))) {
                        model.getHits().add("ssrf:request");
                    }
                    if ((owner.equals("javax/naming/Context") || owner.equals("javax/naming/InitialContext"))
                            && methodName.equals("lookup")) {
                        model.getHits().add("jndi:lookup");
                    }
                    if (owner.equals("javax/naming/InitialContext") && methodName.equals("doLookup")) {
                        model.getHits().add("jndi:lookup");
                    }
                    if ((owner.equals("java/rmi/Naming") && methodName.equals("lookup"))
                            || (owner.equals("java/rmi/registry/Registry") && methodName.equals("lookup"))) {
                        model.getHits().add("rmi:lookup");
                    }
                    if (owner.equals("javax/management/remote/JMXConnectorFactory")
                            && (methodName.equals("connect") || methodName.equals("newJMXConnector"))) {
                        model.getHits().add("jmx:connect");
                    }
                    if ((owner.equals("java/sql/DriverManager") && methodName.equals("getConnection"))
                            || (owner.equals("javax/sql/DataSource") && methodName.equals("getConnection"))
                            || ((owner.equals("java/sql/Statement")
                            || owner.equals("java/sql/PreparedStatement")
                            || owner.equals("java/sql/CallableStatement"))
                            && (methodName.equals("execute")
                            || methodName.equals("executeQuery")
                            || methodName.equals("executeUpdate")
                            || methodName.equals("executeLargeUpdate")
                            || methodName.equals("executeBatch")
                            || methodName.equals("addBatch")))) {
                        model.getHits().add("jdbc:execute");
                    }
                    if (owner.equals("javax/script/ScriptEngine") && methodName.equals("eval")) {
                        model.getHits().add("script:dynamic-eval");
                    }
                    if (owner.equals("jdk/jshell/JShell") && methodName.equals("eval")) {
                        model.getHits().add("script:jshell");
                    }
                    if (owner.equals("java/io/ObjectInputStream") && methodName.equals("readObject")) {
                        model.getHits().add("deser:java-native");
                    }
                    if (owner.equals("java/beans/XMLDecoder") && methodName.equals("readObject")) {
                        model.getHits().add("deser:xml-decoder");
                    }
                    if (owner.equals("org/yaml/snakeyaml/Yaml")
                            && (methodName.equals("load") || methodName.equals("loadAs") || methodName.equals("loadAll"))) {
                        model.getHits().add("deser:yaml");
                    }
                    if (owner.equals("com/thoughtworks/xstream/XStream") && methodName.equals("fromXML")) {
                        model.getHits().add("deser:xstream");
                    }
                    if ((owner.equals("com/caucho/hessian/io/HessianInput") || owner.equals("com/caucho/hessian/io/Hessian2Input"))
                            && methodName.equals("readObject")) {
                        model.getHits().add("deser:hessian");
                    }
                    if (owner.endsWith("/Expression") && methodName.equals("getValue")) {
                        model.getHits().add("spel:evaluate");
                    }
                    if (owner.equals("ognl/Ognl") && methodName.equals("getValue")) {
                        model.getHits().add("ognl:evaluate");
                    }
                    if (owner.equals("org/mvel2/MVEL")
                            && (methodName.equals("eval") || methodName.equals("executeExpression"))) {
                        model.getHits().add("mvel:evaluate");
                    }
                    if (owner.endsWith("JexlExpression") && methodName.equals("evaluate")) {
                        model.getHits().add("jexl:evaluate");
                    }
                    if (owner.equals("bsh/Interpreter") && methodName.equals("eval")) {
                        model.getHits().add("beanshell:evaluate");
                    }
                    if (owner.equals("groovy/lang/GroovyShell") && methodName.equals("evaluate")) {
                        model.getHits().add("groovy:evaluate");
                    }
                    if (owner.equals("groovy/lang/GroovyClassLoader") && methodName.equals("parseClass")) {
                        model.getHits().add("groovy:parse-class");
                    }
                    if (((owner.equals("javax/xml/parsers/DocumentBuilder")
                            || owner.equals("javax/xml/parsers/SAXParser")
                            || owner.equals("org/dom4j/io/SAXReader")
                            || owner.equals("org/jdom2/input/SAXBuilder")
                            || owner.equals("javax/xml/bind/Unmarshaller"))
                            && (methodName.equals("parse") || methodName.equals("read") || methodName.equals("build")))
                            || (owner.equals("javax/xml/stream/XMLInputFactory")
                            && (methodName.equals("createXMLStreamReader") || methodName.equals("createXMLEventReader")))) {
                        model.getHits().add("xxe:parse");
                    }
                    if (((owner.endsWith("/Template") || owner.endsWith("TemplateEngine"))
                            && (methodName.equals("process") || methodName.equals("evaluate")))
                            || (owner.equals("org/apache/velocity/Template") && methodName.equals("merge"))
                            || (owner.equals("org/apache/velocity/app/Velocity") && methodName.equals("evaluate"))) {
                        model.getHits().add("template:execute");
                    }
                    if (methodName.equals("defineClass")) {
                        model.getHits().add("classloading:defineClass");
                    }
                    if (methodName.equals("loadClass") && owner.endsWith("ClassLoader")) {
                        model.getHits().add("classloading:loadClass");
                    }
                }

            };
        }

        private JarClassModel toClassModel() {
            return new JarClassModel(className, superName, interfaces, methods);
        }
    }

    private static final class JarClassModel {
        private final String className;
        private final String superName;
        private final List<String> interfaces;
        private final Map<String, MethodModel> methods;

        private JarClassModel(String className, String superName, List<String> interfaces, Map<String, MethodModel> methods) {
            this.className = className;
            this.superName = superName;
            this.interfaces = interfaces;
            this.methods = methods;
        }

        private String getClassName() {
            return className;
        }

        private String getSuperName() {
            return superName;
        }

        private List<String> getInterfaces() {
            return interfaces;
        }

        private Map<String, MethodModel> getMethods() {
            return methods;
        }
    }

    private static final class SourceClassModel {
        private final String className;
        private final String simpleName;
        private final String packageName;
        private final String superName;
        private final List<String> interfaces;
        private final String location;
        private final Map<String, String> fieldTypes;
        private final Map<String, MethodDeclaration> methods;

        private SourceClassModel(String className,
                                 String simpleName,
                                 String packageName,
                                 String superName,
                                 List<String> interfaces,
                                 String location,
                                 Map<String, String> fieldTypes,
                                 Map<String, MethodDeclaration> methods) {
            this.className = className;
            this.simpleName = simpleName;
            this.packageName = packageName;
            this.superName = superName;
            this.interfaces = interfaces;
            this.location = location;
            this.fieldTypes = fieldTypes;
            this.methods = methods;
        }

        private String getClassName() {
            return className;
        }

        private String getSimpleName() {
            return simpleName;
        }

        private String getPackageName() {
            return packageName;
        }

        private String getSuperName() {
            return superName;
        }

        private List<String> getInterfaces() {
            return interfaces;
        }

        private String getLocation() {
            return location;
        }

        private Map<String, String> getFieldTypes() {
            return fieldTypes;
        }

        private Map<String, MethodDeclaration> getMethods() {
            return methods;
        }
    }

    private static final class SourceTypeContext {
        private final Map<String, String> variableTypes;

        private SourceTypeContext(Map<String, String> variableTypes) {
            this.variableTypes = variableTypes;
        }

        private Map<String, String> getVariableTypes() {
            return variableTypes;
        }
    }

    private static final class SourceProjectIndex {
        private final Map<String, SourceClassModel> byClassName = new LinkedHashMap<String, SourceClassModel>();
        private final Map<String, List<SourceClassModel>> bySimpleName = new LinkedHashMap<String, List<SourceClassModel>>();

        private void add(SourceClassModel classModel) {
            byClassName.put(classModel.getClassName(), classModel);
            if (!bySimpleName.containsKey(classModel.getSimpleName())) {
                bySimpleName.put(classModel.getSimpleName(), new ArrayList<SourceClassModel>());
            }
            bySimpleName.get(classModel.getSimpleName()).add(classModel);
        }

        private SourceClassModel findByClassName(String className) {
            return byClassName.get(className);
        }

        private SourceClassModel findUniqueBySimpleName(String simpleName) {
            List<SourceClassModel> matches = bySimpleName.get(simpleName);
            if (matches == null || matches.size() != 1) {
                return null;
            }
            return matches.get(0);
        }

        private List<SourceClassModel> getClasses() {
            return new ArrayList<SourceClassModel>(byClassName.values());
        }
    }
}
