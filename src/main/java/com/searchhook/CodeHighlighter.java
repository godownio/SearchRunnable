package com.searchhook;

import javax.swing.JTextPane;
import javax.swing.text.BadLocationException;
import javax.swing.text.DefaultHighlighter;
import javax.swing.text.Highlighter;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;
import java.awt.Color;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class CodeHighlighter {
    private static final Set<String> KEYWORDS = new HashSet<String>(Arrays.asList(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char",
            "class", "const", "continue", "default", "do", "double", "else", "enum",
            "extends", "final", "finally", "float", "for", "goto", "if", "implements",
            "import", "instanceof", "int", "interface", "long", "native", "new",
            "package", "private", "protected", "public", "return", "short", "static",
            "strictfp", "super", "switch", "synchronized", "this", "throw", "throws",
            "transient", "try", "void", "volatile", "while"
    ));

    private static final Pattern TOKEN_PATTERN = Pattern.compile(
            "\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|\\b\\d+\\b|\\b[A-Za-z_][A-Za-z0-9_]*\\b|//.*|/\\*[\\s\\S]*?\\*/"
    );

    private static final Highlighter.HighlightPainter RUN_PAINTER =
            new DefaultHighlighter.DefaultHighlightPainter(new Color(210, 235, 255));
    private static final Highlighter.HighlightPainter SINK_PAINTER =
            new DefaultHighlighter.DefaultHighlightPainter(new Color(255, 231, 184));

    private final SimpleAttributeSet defaultStyle = createStyle(new Color(30, 34, 44), false, false);
    private final SimpleAttributeSet keywordStyle = createStyle(new Color(127, 37, 130), true, false);
    private final SimpleAttributeSet commentStyle = createStyle(new Color(106, 115, 125), false, true);
    private final SimpleAttributeSet stringStyle = createStyle(new Color(24, 117, 66), false, false);
    private final SimpleAttributeSet numberStyle = createStyle(new Color(11, 102, 131), false, false);

    public List<Integer> apply(JTextPane textPane, String sourceCode, SearchScanner.Finding finding) {
        textPane.setText(sourceCode);
        StyledDocument document = textPane.getStyledDocument();
        document.setCharacterAttributes(0, document.getLength(), defaultStyle, true);
        applySyntaxStyles(document, sourceCode);
        return applySemanticHighlights(textPane, sourceCode, finding);
    }

    private void applySyntaxStyles(StyledDocument document, String sourceCode) {
        Matcher matcher = TOKEN_PATTERN.matcher(sourceCode);
        while (matcher.find()) {
            String token = matcher.group();
            SimpleAttributeSet style = defaultStyle;
            if (token.startsWith("//") || token.startsWith("/*")) {
                style = commentStyle;
            } else if (token.startsWith("\"") || token.startsWith("'")) {
                style = stringStyle;
            } else if (Character.isDigit(token.charAt(0))) {
                style = numberStyle;
            } else if (KEYWORDS.contains(token)) {
                style = keywordStyle;
            }
            document.setCharacterAttributes(matcher.start(), matcher.end() - matcher.start(), style, true);
        }
    }

    private List<Integer> applySemanticHighlights(JTextPane textPane, String sourceCode, SearchScanner.Finding finding) {
        textPane.getHighlighter().removeAllHighlights();
        highlightAll(textPane, sourceCode, "void run(", RUN_PAINTER);

        List<String> sinkTokens = deriveSinkTokens(finding);
        List<Integer> sinkOffsets = new ArrayList<Integer>();
        for (String token : sinkTokens) {
            sinkOffsets.addAll(highlightAll(textPane, sourceCode, token, SINK_PAINTER));
        }
        Collections.sort(sinkOffsets);
        return sinkOffsets;
    }

    private List<String> deriveSinkTokens(SearchScanner.Finding finding) {
        List<String> tokens = new ArrayList<String>();
        for (String hit : finding.getHits()) {
            if ("reflection:Method.invoke".equals(hit)) {
                tokens.add(".invoke(");
            } else if ("reflection:Constructor.newInstance".equals(hit) || "reflection:newInstance".equals(hit)) {
                tokens.add(".newInstance(");
            } else if ("reflection:accessible-bypass".equals(hit)) {
                tokens.add(".setAccessible(");
                tokens.add(".makeAccessible(");
            } else if ("process:Runtime.exec".equals(hit)) {
                tokens.add(".exec(");
            } else if ("process:ProcessBuilder.start".equals(hit)) {
                tokens.add(".start(");
            } else if ("classloading:Class.forName".equals(hit)) {
                tokens.add("Class.forName(");
            } else if ("classloading:defineClass".equals(hit)) {
                tokens.add("defineClass(");
            } else if ("native:System.load".equals(hit)) {
                tokens.add("System.load(");
                tokens.add("System.loadLibrary(");
            } else if ("script:dynamic-eval".equals(hit)) {
                tokens.add(".eval(");
            } else if ("fs:Files.mutate".equals(hit)) {
                tokens.add("Files.write(");
                tokens.add("Files.delete(");
                tokens.add("Files.move(");
                tokens.add("Files.copy(");
            } else if ("fs:write".equals(hit)) {
                tokens.add(".write(");
            } else if ("network:request".equals(hit)) {
                tokens.add(".openStream(");
                tokens.add(".connect(");
                tokens.add(".send(");
                tokens.add(".newCall(");
            } else if ("ssrf:request".equals(hit)) {
                tokens.add(".openStream(");
                tokens.add(".openConnection(");
                tokens.add(".connect(");
                tokens.add(".send(");
                tokens.add(".sendAsync(");
                tokens.add(".newCall(");
                tokens.add(".execute(");
                tokens.add(".exchange(");
                tokens.add(".getForObject(");
                tokens.add(".getForEntity(");
                tokens.add(".postForObject(");
                tokens.add(".postForEntity(");
            } else if ("jndi:lookup".equals(hit)) {
                tokens.add(".lookup(");
                tokens.add("InitialContext.doLookup(");
            } else if ("rmi:lookup".equals(hit)) {
                tokens.add("Naming.lookup(");
                tokens.add(".lookup(");
            } else if ("jmx:connect".equals(hit)) {
                tokens.add("JMXConnectorFactory.connect(");
                tokens.add("JMXConnectorFactory.newJMXConnector(");
            } else if ("jdbc:execute".equals(hit)) {
                tokens.add("DriverManager.getConnection(");
                tokens.add(".getConnection(");
                tokens.add(".execute(");
                tokens.add(".executeQuery(");
                tokens.add(".executeUpdate(");
                tokens.add(".executeLargeUpdate(");
                tokens.add(".executeBatch(");
                tokens.add(".addBatch(");
            } else if ("deser:java-native".equals(hit)) {
                tokens.add(".readObject(");
            } else if ("deser:xml-decoder".equals(hit)) {
                tokens.add(".readObject(");
            } else if ("deser:yaml".equals(hit)) {
                tokens.add(".load(");
                tokens.add(".loadAs(");
                tokens.add(".loadAll(");
            } else if ("deser:xstream".equals(hit)) {
                tokens.add(".fromXML(");
            } else if ("deser:hessian".equals(hit)) {
                tokens.add(".readObject(");
            } else if ("spel:evaluate".equals(hit)) {
                tokens.add(".getValue(");
            } else if ("ognl:evaluate".equals(hit)) {
                tokens.add("Ognl.getValue(");
            } else if ("mvel:evaluate".equals(hit)) {
                tokens.add("MVEL.eval(");
                tokens.add("MVEL.executeExpression(");
            } else if ("jexl:evaluate".equals(hit)) {
                tokens.add(".evaluate(");
            } else if ("beanshell:evaluate".equals(hit)) {
                tokens.add(".eval(");
            } else if ("groovy:evaluate".equals(hit)) {
                tokens.add(".evaluate(");
            } else if ("groovy:parse-class".equals(hit)) {
                tokens.add(".parseClass(");
            } else if ("xxe:parse".equals(hit)) {
                tokens.add(".parse(");
                tokens.add(".read(");
                tokens.add(".build(");
                tokens.add(".createXMLStreamReader(");
                tokens.add(".createXMLEventReader(");
            } else if ("template:execute".equals(hit)) {
                tokens.add(".process(");
                tokens.add(".merge(");
                tokens.add(".evaluate(");
            } else if ("script:jshell".equals(hit)) {
                tokens.add(".eval(");
            } else if ("classloading:loadClass".equals(hit)) {
                tokens.add(".loadClass(");
            }
        }
        return tokens;
    }

    private List<Integer> highlightAll(JTextPane textPane, String sourceCode, String needle, Highlighter.HighlightPainter painter) {
        List<Integer> offsets = new ArrayList<Integer>();
        if (needle == null || needle.isEmpty()) {
            return offsets;
        }
        int index = sourceCode.indexOf(needle);
        while (index >= 0) {
            try {
                textPane.getHighlighter().addHighlight(index, index + needle.length(), painter);
                offsets.add(Integer.valueOf(index));
            } catch (BadLocationException ignored) {
            }
            index = sourceCode.indexOf(needle, index + needle.length());
        }
        return offsets;
    }

    private SimpleAttributeSet createStyle(Color color, boolean bold, boolean italic) {
        SimpleAttributeSet style = new SimpleAttributeSet();
        StyleConstants.setForeground(style, color);
        StyleConstants.setBold(style, bold);
        StyleConstants.setItalic(style, italic);
        return style;
    }
}
