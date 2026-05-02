package com.searchhook;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.JTextPane;
import javax.swing.KeyStroke;
import javax.swing.SwingWorker;
import javax.swing.WindowConstants;
import javax.swing.UIManager;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ListSelectionModel;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class SearchHookFrame extends JFrame {
    private static final Color PRIMARY = new Color(58, 110, 255);
    private static final Color PANEL_BG = new Color(245, 247, 252);
    private static final Color DESC_BG = new Color(235, 241, 255);

    private final JTextField pathField = new JTextField();
    private final JButton browseButton = new JButton("选择目录");
    private final JButton scanButton = new JButton("开始扫描");
    private final JTextField searchField = new JTextField();
    private final JCheckBox highConfidenceOnly = new JCheckBox("仅高置信度");
    private final JButton resetFilterButton = new JButton("重置筛选");
    private final JButton exportSourceButton = new JButton("导出源码");
    private final JButton prevSinkButton = new JButton("上一个 Sink");
    private final JButton nextSinkButton = new JButton("下一个 Sink");
    private final JLabel statusLabel = new JLabel("就绪");
    private final JLabel summaryLabel = new JLabel("用于扫描 IDEA 项目目录中的源码和 JAR，查找具有危险行为的 Runnable。");
    private final JLabel resultCountLabel = new JLabel("当前结果：0");
    private final JTextArea detailArea = new JTextArea();
    private final JTextPane sourcePane = new JTextPane();
    private final JTextArea chainArea = new JTextArea();
    private final FindingTableModel tableModel = new FindingTableModel();
    private final JTable resultTable = new JTable(tableModel);
    private final SourceCodeService sourceCodeService = new SourceCodeService();
    private final CodeHighlighter codeHighlighter = new CodeHighlighter();
    private SearchScanner.ScanSummary lastSummary;
    private List<SearchScanner.Finding> displayedFindings = new ArrayList<SearchScanner.Finding>();
    private List<Integer> currentSinkOffsets = new ArrayList<Integer>();
    private int sourceLoadVersion = 0;
    private int currentSinkIndex = -1;

    public SearchHookFrame() {
        super("SearchHook");
        installLookAndFeel();
        initUi();
        bindEvents();
    }

    private void installLookAndFeel() {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
        }
    }

    private void initUi() {
        setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);
        setMinimumSize(new Dimension(980, 680));
        setSize(new Dimension(1200, 760));
        setLocationRelativeTo(null);
        getContentPane().setBackground(PANEL_BG);

        JPanel container = new JPanel(new BorderLayout(0, 12));
        container.setBackground(PANEL_BG);
        container.setBorder(new EmptyBorder(14, 14, 14, 14));

        JPanel headerPanel = new JPanel();
        headerPanel.setLayout(new BoxLayout(headerPanel, BoxLayout.Y_AXIS));
        headerPanel.setBackground(PANEL_BG);

        JLabel titleLabel = new JLabel("SearchHook");
        titleLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 24));

        JPanel descPanel = new JPanel(new BorderLayout());
        descPanel.setBackground(DESC_BG);
        descPanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(210, 222, 255)),
                new EmptyBorder(10, 12, 10, 12)
        ));
        summaryLabel.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        descPanel.add(summaryLabel, BorderLayout.CENTER);

        JLabel hintLabel = new JLabel("功能说明：选择项目目录后开始扫描；支持 Ctrl+F 聚焦结果筛选，并可在源码页签中跳转 sink。");
        hintLabel.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        hintLabel.setForeground(new Color(90, 98, 120));

        headerPanel.add(titleLabel);
        headerPanel.add(Box.createVerticalStrut(8));
        headerPanel.add(descPanel);
        headerPanel.add(Box.createVerticalStrut(6));
        headerPanel.add(hintLabel);

        JPanel pathPanel = new JPanel(new BorderLayout(8, 8));
        pathPanel.setBackground(PANEL_BG);
        pathPanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(220, 224, 232)),
                new EmptyBorder(12, 12, 12, 12)
        ));

        JLabel pathLabel = new JLabel("项目目录");
        pathLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
        pathPanel.add(pathLabel, BorderLayout.WEST);
        pathField.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        pathPanel.add(pathField, BorderLayout.CENTER);

        JPanel actionPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        actionPanel.setBackground(PANEL_BG);
        actionPanel.add(browseButton);
        actionPanel.add(scanButton);
        pathPanel.add(actionPanel, BorderLayout.EAST);

        styleButton(browseButton, new Color(230, 234, 242), new Color(35, 40, 52));
        styleButton(scanButton, PRIMARY, Color.WHITE);

        JPanel filterPanel = new JPanel(new BorderLayout(8, 8));
        filterPanel.setBackground(PANEL_BG);
        filterPanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(220, 224, 232)),
                new EmptyBorder(10, 12, 10, 12)
        ));

        JLabel searchLabel = new JLabel("结果筛选");
        searchLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
        filterPanel.add(searchLabel, BorderLayout.WEST);
        searchField.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        searchField.setToolTipText("Ctrl+F 聚焦筛选框；可按类名、位置、命中规则搜索");
        filterPanel.add(searchField, BorderLayout.CENTER);

        JPanel filterActions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        filterActions.setBackground(PANEL_BG);
        highConfidenceOnly.setBackground(PANEL_BG);
        highConfidenceOnly.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        styleButton(resetFilterButton, new Color(240, 242, 247), new Color(35, 40, 52));
        styleButton(exportSourceButton, new Color(240, 242, 247), new Color(35, 40, 52));
        styleButton(prevSinkButton, new Color(240, 242, 247), new Color(35, 40, 52));
        styleButton(nextSinkButton, new Color(240, 242, 247), new Color(35, 40, 52));
        filterActions.add(highConfidenceOnly);
        filterActions.add(resetFilterButton);
        filterActions.add(prevSinkButton);
        filterActions.add(nextSinkButton);
        filterActions.add(exportSourceButton);
        filterPanel.add(filterActions, BorderLayout.EAST);

        JPanel resultsPanel = new JPanel(new BorderLayout(0, 8));
        resultsPanel.setBackground(PANEL_BG);

        JPanel resultHeader = new JPanel(new BorderLayout());
        resultHeader.setBackground(PANEL_BG);
        JLabel tableTitleLabel = new JLabel("扫描结果");
        tableTitleLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 14));
        resultCountLabel.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        resultCountLabel.setForeground(new Color(90, 98, 120));
        resultHeader.add(tableTitleLabel, BorderLayout.WEST);
        resultHeader.add(resultCountLabel, BorderLayout.EAST);

        configureResultTable();

        JScrollPane tableScrollPane = new JScrollPane(resultTable);
        tableScrollPane.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(220, 224, 232)),
                new EmptyBorder(4, 4, 4, 4)
        ));

        detailArea.setEditable(false);
        detailArea.setLineWrap(true);
        detailArea.setWrapStyleWord(true);
        detailArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        detailArea.setBackground(Color.WHITE);
        detailArea.setText("请选择一个扫描结果查看详情。");

        JScrollPane detailScrollPane = new JScrollPane(detailArea);
        detailScrollPane.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(220, 224, 232)),
                new EmptyBorder(4, 4, 4, 4)
        ));

        sourcePane.setEditable(false);
        sourcePane.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        sourcePane.setBackground(Color.WHITE);
        sourcePane.setText("请选择一个扫描结果查看源码或反编译结果。");

        JScrollPane sourceScrollPane = new JScrollPane(sourcePane);
        sourceScrollPane.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(220, 224, 232)),
                new EmptyBorder(4, 4, 4, 4)
        ));

        chainArea.setEditable(false);
        chainArea.setLineWrap(true);
        chainArea.setWrapStyleWord(true);
        chainArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        chainArea.setBackground(Color.WHITE);
        chainArea.setText("请选择一个扫描结果查看调用链。");

        JScrollPane chainScrollPane = new JScrollPane(chainArea);
        chainScrollPane.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(220, 224, 232)),
                new EmptyBorder(4, 4, 4, 4)
        ));

        JTabbedPane bottomTabs = new JTabbedPane();
        bottomTabs.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        bottomTabs.addTab("详情", detailScrollPane);
        bottomTabs.addTab("调用链", chainScrollPane);
        bottomTabs.addTab("源码", sourceScrollPane);

        JSplitPane splitPane = new JSplitPane(JSplitPane.VERTICAL_SPLIT, tableScrollPane, bottomTabs);
        splitPane.setResizeWeight(0.62);
        splitPane.setBorder(BorderFactory.createEmptyBorder());
        splitPane.setBackground(PANEL_BG);

        resultsPanel.add(resultHeader, BorderLayout.NORTH);
        resultsPanel.add(splitPane, BorderLayout.CENTER);

        JPanel footerPanel = new JPanel(new BorderLayout());
        footerPanel.setBackground(PANEL_BG);
        footerPanel.setBorder(new EmptyBorder(2, 2, 0, 2));
        statusLabel.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        statusLabel.setForeground(new Color(80, 88, 108));
        footerPanel.add(statusLabel, BorderLayout.WEST);

        JPanel topStack = new JPanel();
        topStack.setLayout(new BoxLayout(topStack, BoxLayout.Y_AXIS));
        topStack.setBackground(PANEL_BG);
        topStack.add(headerPanel);
        topStack.add(Box.createVerticalStrut(12));
        topStack.add(pathPanel);
        topStack.add(Box.createVerticalStrut(10));
        topStack.add(filterPanel);

        container.add(topStack, BorderLayout.NORTH);
        container.add(resultsPanel, BorderLayout.CENTER);
        container.add(footerPanel, BorderLayout.SOUTH);

        getContentPane().setLayout(new BorderLayout());
        getContentPane().add(container, BorderLayout.CENTER);
    }

    private void bindEvents() {
        browseButton.addActionListener(e -> chooseDirectory());
        scanButton.addActionListener(e -> startScan());
        resetFilterButton.addActionListener(e -> resetFilters());
        exportSourceButton.addActionListener(e -> exportSelectedSource());
        highConfidenceOnly.addActionListener(e -> applyFilters());
        prevSinkButton.addActionListener(e -> jumpToSink(false));
        nextSinkButton.addActionListener(e -> jumpToSink(true));
        searchField.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                applyFilters();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                applyFilters();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                applyFilters();
            }
        });
        resultTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                updateDetailArea();
            }
        });

        getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(KeyEvent.VK_F, KeyEvent.CTRL_DOWN_MASK), "focusSearch");
        getRootPane().getActionMap().put("focusSearch", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                searchField.requestFocusInWindow();
                searchField.selectAll();
            }
        });
    }

    private void chooseDirectory() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setDialogTitle("选择待扫描项目目录");
        if (!pathField.getText().trim().isEmpty()) {
            chooser.setCurrentDirectory(Paths.get(pathField.getText().trim()).toFile());
        }

        int result = chooser.showOpenDialog(this);
        if (result == JFileChooser.APPROVE_OPTION) {
            pathField.setText(chooser.getSelectedFile().getAbsolutePath());
        }
    }

    private void startScan() {
        final String rawPath = pathField.getText().trim();
        if (rawPath.isEmpty()) {
            JOptionPane.showMessageDialog(this, "请先选择要扫描的项目目录。", "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        final Path root = Paths.get(rawPath).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            JOptionPane.showMessageDialog(this, "目录不存在或不可访问：" + root, "错误", JOptionPane.ERROR_MESSAGE);
            return;
        }

        setScanning(true);
        statusLabel.setText("正在扫描：" + root);
        detailArea.setText("正在扫描目录：\n" + root + "\n\n请稍候...");
        chainArea.setText("等待扫描结果...");
        sourcePane.setText("等待扫描结果...");
        currentSinkOffsets = new ArrayList<Integer>();
        currentSinkIndex = -1;
        tableModel.setRows(Collections.<SearchScanner.Finding>emptyList());
        displayedFindings = new ArrayList<SearchScanner.Finding>();
        resultCountLabel.setText("当前结果：0");

        SwingWorker<SearchScanner.ScanSummary, Void> worker = new SwingWorker<SearchScanner.ScanSummary, Void>() {
            @Override
            protected SearchScanner.ScanSummary doInBackground() throws Exception {
                SearchScanner scanner = new SearchScanner();
                return scanner.scan(root);
            }

            @Override
            protected void done() {
                setScanning(false);
                try {
                    lastSummary = get();
                    applyFilters();
                    statusLabel.setText("扫描完成，共发现 " + lastSummary.getFindings().size() + " 条可疑 Runnable 结果。");
                } catch (Exception ex) {
                    detailArea.setText("扫描失败：\n" + ex.getMessage());
                    chainArea.setText("扫描失败，无法生成调用链。");
                    sourcePane.setText("扫描失败，无法加载源码。");
                    statusLabel.setText("扫描失败");
                    JOptionPane.showMessageDialog(SearchHookFrame.this, "扫描失败：" + ex.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
                }
            }
        };
        worker.execute();
    }

    private void setScanning(boolean scanning) {
        browseButton.setEnabled(!scanning);
        scanButton.setEnabled(!scanning);
        pathField.setEnabled(!scanning);
        searchField.setEnabled(!scanning);
        highConfidenceOnly.setEnabled(!scanning);
        resetFilterButton.setEnabled(!scanning);
        exportSourceButton.setEnabled(!scanning);
        prevSinkButton.setEnabled(!scanning);
        nextSinkButton.setEnabled(!scanning);
        if (scanning) {
            scanButton.setText("扫描中...");
        } else {
            scanButton.setText("开始扫描");
        }
    }

    private void styleButton(JButton button, Color background, Color foreground) {
        button.setFocusPainted(false);
        button.setBackground(background);
        button.setForeground(foreground);
        button.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
        button.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(background.darker()),
                new EmptyBorder(7, 12, 7, 12)
        ));
    }

    private void configureResultTable() {
        resultTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        resultTable.setRowHeight(26);
        resultTable.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        resultTable.getTableHeader().setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
        resultTable.setFillsViewportHeight(true);
        resultTable.setGridColor(new Color(230, 234, 242));
        resultTable.setShowVerticalLines(false);
    }

    private void applyFilters() {
        if (lastSummary == null) {
            tableModel.setRows(Collections.<SearchScanner.Finding>emptyList());
            displayedFindings = new ArrayList<SearchScanner.Finding>();
            resultCountLabel.setText("当前结果：0");
            chainArea.setText("请先执行一次扫描。");
            sourcePane.setText("请先执行一次扫描。");
            return;
        }

        String keyword = searchField.getText().trim().toLowerCase();
        List<SearchScanner.Finding> filtered = new ArrayList<SearchScanner.Finding>();
        for (SearchScanner.Finding finding : lastSummary.getFindings()) {
            if (highConfidenceOnly.isSelected() && finding.getConfidence() < 3) {
                continue;
            }
            if (!keyword.isEmpty()) {
                String haystack = (finding.getClassName() + " " + finding.getLocation() + " "
                        + finding.getSourceType() + " " + finding.getHitsText()).toLowerCase();
                if (!haystack.contains(keyword)) {
                    continue;
                }
            }
            filtered.add(finding);
        }

        displayedFindings = filtered;
        tableModel.setRows(filtered);
        resultCountLabel.setText("当前结果：" + filtered.size() + " / " + lastSummary.getFindings().size());

        if (filtered.isEmpty()) {
            detailArea.setText("当前筛选条件下没有结果。");
            chainArea.setText("当前筛选条件下没有结果。");
            sourcePane.setText("当前筛选条件下没有结果。");
            statusLabel.setText("筛选完成，未命中结果。");
            return;
        }

        resultTable.getSelectionModel().setSelectionInterval(0, 0);
        updateDetailArea();
        statusLabel.setText("筛选完成，显示 " + filtered.size() + " 条结果。");
    }

    private void resetFilters() {
        searchField.setText("");
        highConfidenceOnly.setSelected(false);
        applyFilters();
    }

    private void updateDetailArea() {
        int row = resultTable.getSelectedRow();
        if (row < 0 || row >= displayedFindings.size()) {
            detailArea.setText("请选择一个扫描结果查看详情。");
            chainArea.setText("请选择一个扫描结果查看调用链。");
            sourcePane.setText("请选择一个扫描结果查看源码或反编译结果。");
            return;
        }

        SearchScanner.Finding finding = displayedFindings.get(row);
        StringBuilder builder = new StringBuilder();
        builder.append("类名: ").append(finding.getClassName()).append('\n');
        builder.append("置信度: ").append(finding.getConfidenceText()).append('\n');
        builder.append("来源类型: ").append(finding.getSourceType()).append('\n');
        builder.append("位置: ").append(finding.getLocation()).append('\n');
        builder.append('\n');
        builder.append("命中规则:\n");
        for (String hit : finding.getHits()) {
            builder.append("- ").append(hit).append('\n');
        }
        builder.append('\n');
        builder.append("结果摘要:\n");
        builder.append("该类实现或继承了 Runnable，并在 run 调用链中命中了高风险行为。");
        detailArea.setText(builder.toString());
        detailArea.setCaretPosition(0);
        chainArea.setText(finding.getCallChainsText());
        chainArea.setCaretPosition(0);
        loadSourceForFinding(finding);
    }

    private void loadSourceForFinding(final SearchScanner.Finding finding) {
        if (lastSummary == null) {
            sourcePane.setText("请先执行一次扫描。");
            return;
        }

        final int requestId = ++sourceLoadVersion;
        final Path root = lastSummary.getRoot();
        sourcePane.setText("正在加载源码：\n" + finding.getClassName() + "\n\n请稍候...");

        SwingWorker<String, Void> worker = new SwingWorker<String, Void>() {
            @Override
            protected String doInBackground() {
                return sourceCodeService.loadSource(root, finding);
            }

            @Override
            protected void done() {
                if (requestId != sourceLoadVersion) {
                    return;
                }
                try {
                    String source = get();
                    currentSinkOffsets = codeHighlighter.apply(sourcePane, source, finding);
                    currentSinkIndex = currentSinkOffsets.isEmpty() ? -1 : 0;
                    sourcePane.setCaretPosition(0);
                    if (!currentSinkOffsets.isEmpty()) {
                        moveCaretToOffset(currentSinkOffsets.get(currentSinkIndex).intValue());
                    }
                } catch (Exception ex) {
                    sourcePane.setText("源码加载失败：\n" + ex.getMessage());
                    currentSinkOffsets = new ArrayList<Integer>();
                    currentSinkIndex = -1;
                }
            }
        };
        worker.execute();
    }

    private void jumpToSink(boolean forward) {
        if (currentSinkOffsets.isEmpty()) {
            statusLabel.setText("当前源码中没有可跳转的 sink。");
            return;
        }
        if (currentSinkIndex < 0) {
            currentSinkIndex = 0;
        } else if (forward) {
            currentSinkIndex = (currentSinkIndex + 1) % currentSinkOffsets.size();
        } else {
            currentSinkIndex = (currentSinkIndex - 1 + currentSinkOffsets.size()) % currentSinkOffsets.size();
        }
        moveCaretToOffset(currentSinkOffsets.get(currentSinkIndex).intValue());
        statusLabel.setText("已定位到第 " + (currentSinkIndex + 1) + " 个 sink，共 " + currentSinkOffsets.size() + " 个。");
    }

    private void moveCaretToOffset(int offset) {
        int safeOffset = Math.max(0, Math.min(offset, sourcePane.getDocument().getLength()));
        sourcePane.requestFocusInWindow();
        sourcePane.setCaretPosition(safeOffset);
    }

    private void exportSelectedSource() {
        int row = resultTable.getSelectedRow();
        if (row < 0 || row >= displayedFindings.size()) {
            JOptionPane.showMessageDialog(this, "请先选择一个扫描结果。", "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (lastSummary == null) {
            JOptionPane.showMessageDialog(this, "请先执行一次扫描。", "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        SearchScanner.Finding finding = displayedFindings.get(row);
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("导出源码或反编译结果");
        chooser.setSelectedFile(new java.io.File(safeFileName(finding.getClassName()) + ".java"));
        int result = chooser.showSaveDialog(this);
        if (result != JFileChooser.APPROVE_OPTION) {
            return;
        }

        try {
            Path outputFile = chooser.getSelectedFile().toPath();
            String source = sourceCodeService.loadSource(lastSummary.getRoot(), finding);
            Files.write(outputFile, source.getBytes(StandardCharsets.UTF_8));
            statusLabel.setText("源码已导出到：" + outputFile);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "导出失败：" + ex.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
        }
    }

    private String safeFileName(String className) {
        return className.replace('\\', '_')
                .replace('/', '_')
                .replace(':', '_')
                .replace('*', '_')
                .replace('?', '_')
                .replace('"', '_')
                .replace('<', '_')
                .replace('>', '_')
                .replace('|', '_');
    }

    private static final class FindingTableModel extends AbstractTableModel {
        private final String[] columns = new String[]{"置信度", "类名", "来源", "位置", "命中规则"};
        private List<SearchScanner.Finding> rows = new ArrayList<SearchScanner.Finding>();

        private void setRows(List<SearchScanner.Finding> rows) {
            this.rows = new ArrayList<SearchScanner.Finding>(rows);
            fireTableDataChanged();
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return columns.length;
        }

        @Override
        public String getColumnName(int column) {
            return columns[column];
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            SearchScanner.Finding finding = rows.get(rowIndex);
            switch (columnIndex) {
                case 0:
                    return finding.getConfidenceText();
                case 1:
                    return finding.getClassName();
                case 2:
                    return finding.getSourceType();
                case 3:
                    return finding.getLocation();
                case 4:
                    return finding.getHitsText();
                default:
                    return "";
            }
        }
    }
}
