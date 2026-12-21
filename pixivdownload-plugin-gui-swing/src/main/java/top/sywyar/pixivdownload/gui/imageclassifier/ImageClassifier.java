package top.sywyar.pixivdownload.gui.imageclassifier;

import top.sywyar.pixivdownload.guiswing.SwingHost;

import lombok.extern.slf4j.Slf4j;
import top.sywyar.pixivdownload.gui.i18n.GuiMessages;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiHost;

import javax.swing.*;
import javax.swing.Timer;
import java.awt.*;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.StringSelection;
import java.awt.event.*;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.List;
import java.util.Properties;

@Slf4j
public class ImageClassifier extends JFrame {

    // =========================================================================
    // 常量
    // =========================================================================

    private static final int    GROUP_SIZE         = 10;

    // UI 配色
    private static final Color C_BG          = new Color(242, 243, 247);
    private static final Color C_PANEL       = Color.WHITE;
    private static final Color C_BORDER      = new Color(218, 220, 226);
    private static final Color C_PRIMARY     = new Color(59, 120, 231);
    private static final Color C_DANGER      = new Color(211, 77, 42);
    private static final Color C_NEUTRAL     = new Color(100, 108, 122);
    private static final Color C_TEXT        = new Color(30, 34, 40);
    private static final Color C_TEXT_MUTED  = new Color(110, 118, 132);
    private static final Color C_THUMB_BG    = new Color(232, 233, 238);
    private static final Color C_ROW_ALT     = new Color(249, 250, 252);

    // =========================================================================
    // 状态
    // =========================================================================

    private File       parentFolder;
    private List<File> subFolders = List.of();
    private int        currentFolderIndex = 0;
    private List<File> currentImages = List.of();
    private int        currentGroupIndex  = 0;
    private volatile DesktopUiHost.ImageClassifierServer serverStatus =
            new DesktopUiHost.ImageClassifierServer(false, "");
    private Long       currentArtworkId   = null;

    // =========================================================================
    // 配置
    // =========================================================================

    private Properties   config;
    private List<String> targetFolders;
    private List<String> folderRemarks;
    private final String rootFolder;
    private final int    closeOperation;

    // =========================================================================
    // UI 组件
    // =========================================================================

    private JTextField folderPathField;
    private JTextField targetFolderField;
    private JLabel     remarkLabel;
    private JLabel     statusLabel;
    private JLabel     serverStatusLabel;
    private JLabel[]   thumbnailLabels;
    private JPanel     thumbnailsPanel;
    private JPanel     categoriesPanel;
    private JButton    openFolderButton;
    private JButton    browseFolderButton;
    private JButton    settingsButton;
    private JButton    classifyButton;
    private JButton    skipFolderButton;
    private JButton    prevFolderButton;
    private JButton    prevGroupButton;
    private JButton    nextGroupButton;
    private JButton    refreshButton;

    // =========================================================================
    // 工具
    // =========================================================================

    private final ThumbnailManager thumbnailManager = new ThumbnailManager();
    private final ClassifierTask<Optional<DesktopUiHost.ImageClassifierArtwork>> artworkLoader = new ClassifierTask<>();
    private final ClassifierTask<DesktopUiHost.ImageClassifierServer> serverChecker = new ClassifierTask<>();
    private String copiedStatus;
    final Timer copyFeedbackTimer = new Timer(1500, event -> {
        if (copiedStatus != null) statusLabel.setText(copiedStatus);
        copiedStatus = null;
    });

    // =========================================================================
    // 构造 & 入口
    // =========================================================================

    public ImageClassifier() {
        this(true);
    }

    public ImageClassifier(boolean exitOnClose) {
        this.rootFolder = SwingHost.context().rootFolder();
        this.closeOperation = exitOnClose ? JFrame.EXIT_ON_CLOSE : JFrame.DISPOSE_ON_CLOSE;
        loadConfig();
        initUI();
        checkServerStatus();
        autoOpenDefaultFolder();
    }

    @Override
    public void dispose() {
        cancelCopyFeedback();
        artworkLoader.close();
        serverChecker.close();
        thumbnailManager.shutdown();
        for (JLabel label : thumbnailLabels) {
            if (label != null) label.setIcon(null);
        }
        super.dispose();
    }

    // =========================================================================
    // 配置管理
    // =========================================================================

    private void loadConfig() {
        config = new Properties();
        config.setProperty("show.skip.button", "true");
        config.setProperty("server.url", "");
        targetFolders = new ArrayList<>();
        folderRemarks = new ArrayList<>();

        try {
            applySettings(SwingHost.host().loadImageClassifierSettings(rootFolder));
        } catch (IOException e) {
            log.warn(logMessage("gui.image-classifier.log.config-load-fallback", e.getMessage()));
        }
    }

    private void applySettings(DesktopUiHost.ImageClassifierSettings settings) {
        config.setProperty("default.folder", settings.defaultFolder());
        config.setProperty("show.skip.button", Boolean.toString(settings.showSkipButton()));
        config.setProperty("server.url", settings.serverUrl());
        targetFolders.clear();
        folderRemarks.clear();
        for (DesktopUiHost.ImageClassifierTarget target : settings.targets()) {
            targetFolders.add(stripTrailingSlash(target.folder()));
            folderRemarks.add(target.remark());
        }
    }

    private boolean saveConfig(DesktopUiHost.ImageClassifierSettings settings) {
        try {
            SwingHost.host().saveImageClassifierSettings(rootFolder, settings);
            applySettings(settings);
            log.info(logMessage("gui.image-classifier.log.config-saved"));
            return true;
        } catch (IOException e) {
            log.error(logMessage("gui.image-classifier.log.config-save-failed", e.getMessage()));
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.dialog.config-save-failed.message", e.getMessage()),
                    message("gui.dialog.error.title"),
                    JOptionPane.ERROR_MESSAGE
            );
            return false;
        }
    }

    // =========================================================================
    // UI 初始化
    // =========================================================================

    private void initUI() {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception e) {
            log.error(e.getMessage(), e);
        }

        setTitle(message("gui.tools.card.image-classifier.title"));
        setDefaultCloseOperation(closeOperation);
        setSize(1340, 800);
        setLocationRelativeTo(null);

        JPanel mainPanel = new JPanel(new BorderLayout(0, 0));
        mainPanel.setBackground(C_BG);
        mainPanel.add(buildTopPanel(),    BorderLayout.NORTH);
        mainPanel.add(buildCenterPanel(), BorderLayout.CENTER);
        mainPanel.add(buildRightPanel(),  BorderLayout.EAST);
        mainPanel.add(buildStatusPanel(), BorderLayout.SOUTH);

        add(mainPanel);
        setupEventListeners();
        updateNavigationButtons();
    }

    /** 顶部工具栏：路径输入 + 操作按钮 + 服务器状态 */
    private JPanel buildTopPanel() {
        JPanel bar = new JPanel(new BorderLayout());
        bar.setBackground(C_PANEL);
        bar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, C_BORDER),
                BorderFactory.createEmptyBorder(8, 12, 8, 12)));

        // 左侧
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        left.setOpaque(false);

        JLabel pathLabel = new JLabel(message("gui.image-classifier.label.folder-path"));
        pathLabel.setFont(new Font("微软雅黑", Font.PLAIN, 13));
        pathLabel.setForeground(C_TEXT_MUTED);
        left.add(pathLabel);

        folderPathField = new JTextField(32);
        folderPathField.setFont(new Font("微软雅黑", Font.PLAIN, 13));
        folderPathField.setForeground(C_TEXT);
        folderPathField.setText(config.getProperty("default.folder", ""));
        left.add(folderPathField);

        openFolderButton = styledButton(message("gui.image-classifier.button.open"), C_PRIMARY);
        browseFolderButton = styledButton(message("gui.button.browse"), C_NEUTRAL);
        settingsButton = styledButton(message("gui.image-classifier.button.settings"), C_NEUTRAL);
        left.add(openFolderButton);
        left.add(browseFolderButton);
        left.add(settingsButton);

        // 右侧：服务器状态
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        right.setOpaque(false);
        serverStatusLabel = new JLabel(message("gui.image-classifier.server.detecting"));
        serverStatusLabel.setFont(new Font("微软雅黑", Font.PLAIN, 13));
        serverStatusLabel.setForeground(C_TEXT_MUTED);
        right.add(serverStatusLabel);

        bar.add(left,  BorderLayout.WEST);
        bar.add(right, BorderLayout.EAST);
        return bar;
    }

    /** 中央区域：2×5 缩略图 + 分组翻页导航 */
    private JPanel buildCenterPanel() {
        JPanel wrap = new JPanel(new BorderLayout(0, 0));
        wrap.setBackground(C_BG);
        wrap.setBorder(BorderFactory.createEmptyBorder(12, 12, 0, 8));

        // ── 缩略图网格 ──
        thumbnailsPanel = new JPanel(new GridLayout(2, 5, 8, 8));
        thumbnailsPanel.setBackground(C_BG);

        thumbnailLabels = new JLabel[GROUP_SIZE];
        for (int i = 0; i < GROUP_SIZE; i++) {
            thumbnailLabels[i] = new JLabel("", JLabel.CENTER);
            thumbnailLabels[i].setOpaque(true);
            thumbnailLabels[i].setBackground(C_THUMB_BG);
            thumbnailLabels[i].setForeground(C_TEXT_MUTED);
            thumbnailLabels[i].setFont(new Font("微软雅黑", Font.PLAIN, 12));
            thumbnailLabels[i].setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(C_BORDER, 1),
                    BorderFactory.createEmptyBorder(4, 4, 4, 4)));
            thumbnailLabels[i].setPreferredSize(new Dimension(160, 160));
            thumbnailsPanel.add(thumbnailLabels[i]);

            final int slotIndex = i;
            thumbnailLabels[i].addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    int imgIndex = currentGroupIndex * GROUP_SIZE + slotIndex;
                    if (imgIndex < currentImages.size()
                            && thumbnailLabels[slotIndex].getIcon() != null) {
                        openImageViewer(imgIndex);
                    }
                }
            });
        }

        // ── 翻页导航 ──
        JPanel navPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 16, 10));
        navPanel.setBackground(C_BG);
        prevGroupButton = styledButton(message("gui.image-classifier.button.prev-group"), C_NEUTRAL);
        nextGroupButton = styledButton(message("gui.image-classifier.button.next-group"), C_NEUTRAL);
        prevGroupButton.setPreferredSize(new Dimension(130, 34));
        nextGroupButton.setPreferredSize(new Dimension(130, 34));
        navPanel.add(prevGroupButton);
        navPanel.add(nextGroupButton);

        wrap.add(thumbnailsPanel, BorderLayout.CENTER);
        wrap.add(navPanel,        BorderLayout.SOUTH);
        return wrap;
    }

    /** 右侧面板：分类说明（滚动列表）+ 操作区 */
    private JPanel buildRightPanel() {
        JPanel right = new JPanel(new BorderLayout(0, 8));
        right.setBackground(C_BG);
        right.setBorder(BorderFactory.createEmptyBorder(12, 8, 0, 12));
        right.setPreferredSize(new Dimension(280, 0));

        // ── 分类说明（可滚动） ──
        categoriesPanel = new JPanel();
        categoriesPanel.setLayout(new BoxLayout(categoriesPanel, BoxLayout.Y_AXIS));
        categoriesPanel.setBackground(C_PANEL);
        updateCategoriesPanel();

        JScrollPane catScroll = new JScrollPane(categoriesPanel,
                JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        catScroll.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder(
                        BorderFactory.createLineBorder(C_BORDER),
                        message("gui.image-classifier.section.categories"),
                        javax.swing.border.TitledBorder.LEFT,
                        javax.swing.border.TitledBorder.TOP,
                        new Font("微软雅黑", Font.BOLD, 13)),
                BorderFactory.createEmptyBorder(0, 0, 0, 0)));

        // ── 操作区 ──
        JPanel actionPanel = new JPanel(new BorderLayout(0, 8));
        actionPanel.setBackground(C_BG);
        actionPanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder(
                        BorderFactory.createLineBorder(C_BORDER),
                        message("gui.image-classifier.section.classify"),
                        javax.swing.border.TitledBorder.LEFT,
                        javax.swing.border.TitledBorder.TOP,
                        new Font("微软雅黑", Font.BOLD, 13)),
                BorderFactory.createEmptyBorder(4, 6, 8, 6)));

        // 编号输入行
        JPanel inputRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        inputRow.setOpaque(false);
        JLabel numLabel = new JLabel(message("gui.image-classifier.label.number") + message("gui.punctuation.colon"));
        numLabel.setFont(new Font("微软雅黑", Font.PLAIN, 13));
        numLabel.setForeground(C_TEXT_MUTED);
        targetFolderField = new JTextField(4);
        targetFolderField.setFont(new Font("微软雅黑", Font.PLAIN, 14));
        remarkLabel = new JLabel(targetFolderHint("gui.image-classifier.hint.number.range-short"));
        remarkLabel.setFont(new Font("微软雅黑", Font.PLAIN, 12));
        remarkLabel.setForeground(C_TEXT_MUTED);
        inputRow.add(numLabel);
        inputRow.add(targetFolderField);
        inputRow.add(remarkLabel);

        // 四个操作按钮（2×2 网格）
        classifyButton = styledButton(message("gui.image-classifier.button.classify-folder"), C_PRIMARY);
        skipFolderButton = styledButton(message("gui.image-classifier.button.skip-folder"), C_DANGER);
        prevFolderButton = styledButton(message("gui.image-classifier.button.prev-folder"), C_NEUTRAL);
        refreshButton = styledButton(message("gui.image-classifier.button.refresh-thumbnails"), C_NEUTRAL);
        skipFolderButton.setVisible(Boolean.parseBoolean(config.getProperty("show.skip.button", "true")));

        JPanel btnGrid = new JPanel(new GridLayout(2, 2, 6, 6));
        btnGrid.setOpaque(false);
        btnGrid.add(classifyButton);
        btnGrid.add(skipFolderButton);
        btnGrid.add(prevFolderButton);
        btnGrid.add(refreshButton);

        actionPanel.add(inputRow, BorderLayout.NORTH);
        actionPanel.add(btnGrid,  BorderLayout.CENTER);

        right.add(catScroll,    BorderLayout.CENTER);
        right.add(actionPanel,  BorderLayout.SOUTH);
        return right;
    }

    /** 底部状态栏 */
    private JPanel buildStatusPanel() {
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 6));
        bar.setBackground(C_PANEL);
        bar.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, C_BORDER));
        statusLabel = new JLabel(message("gui.image-classifier.status.select-parent-folder"));
        statusLabel.setFont(new Font("微软雅黑", Font.PLAIN, 13));
        statusLabel.setForeground(C_TEXT_MUTED);
        bar.add(statusLabel);
        return bar;
    }

    /** 刷新分类说明列表 */
    private void updateCategoriesPanel() {
        categoriesPanel.removeAll();
        for (int i = 0; i < targetFolders.size(); i++) {
            boolean alt = (i % 2 == 1);
            JPanel row = new JPanel(new BorderLayout());
            row.setBackground(alt ? C_ROW_ALT : C_PANEL);
            row.setOpaque(true);
            row.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, C_BORDER),
                    BorderFactory.createEmptyBorder(6, 10, 6, 8)));
            row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 52));

            JLabel index = new JLabel(String.valueOf(i));
            index.setFont(new Font("微软雅黑", Font.BOLD, 14));
            index.setForeground(C_PRIMARY);
            index.setPreferredSize(new Dimension(22, 0));
            index.setHorizontalAlignment(SwingConstants.CENTER);

            JPanel textCol = new JPanel();
            textCol.setLayout(new BoxLayout(textCol, BoxLayout.Y_AXIS));
            textCol.setOpaque(false);
            JLabel name = new JLabel(folderRemarks.get(i));
            name.setFont(new Font("微软雅黑", Font.PLAIN, 13));
            name.setForeground(C_TEXT);
            JLabel path = new JLabel(targetFolders.get(i));
            path.setFont(new Font("微软雅黑", Font.PLAIN, 11));
            path.setForeground(C_TEXT_MUTED);
            textCol.add(name);
            textCol.add(path);

            row.add(index,   BorderLayout.WEST);
            row.add(textCol, BorderLayout.CENTER);

            final int folderIndex = i;
            MouseAdapter clickToFill = new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    targetFolderField.setText(String.valueOf(folderIndex));
                    targetFolderField.requestFocus();
                }
                @Override
                public void mouseEntered(MouseEvent e) {
                    row.setBackground(C_PRIMARY.brighter());
                }
                @Override
                public void mouseExited(MouseEvent e) {
                    row.setBackground(alt ? C_ROW_ALT : C_PANEL);
                }
            };
            row.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            row.addMouseListener(clickToFill);
            index.addMouseListener(clickToFill);
            name.addMouseListener(clickToFill);
            path.addMouseListener(clickToFill);

            categoriesPanel.add(row);
        }
        categoriesPanel.revalidate();
        categoriesPanel.repaint();
    }

    /** 统一按钮样式：彩色背景、白色文字、固定高度 */
    private JButton styledButton(String text, Color bg) {
        JButton btn = new JButton(text);
        btn.setFont(new Font("微软雅黑", Font.BOLD, 13));
        btn.setBackground(bg);
        btn.setForeground(Color.WHITE);
        btn.setFocusPainted(false);
        btn.setOpaque(true);
        btn.setBorderPainted(false);
        btn.setPreferredSize(new Dimension(btn.getPreferredSize().width, 34));
        btn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return btn;
    }

    private void setupEventListeners() {
        openFolderButton.addActionListener(e -> openParentFolderFromField());
        browseFolderButton.addActionListener(e -> browseParentFolder());
        settingsButton.addActionListener(e -> showSettingsDialog());

        prevGroupButton.addActionListener(e -> showPreviousGroup());
        nextGroupButton.addActionListener(e -> showNextGroup());

        classifyButton.addActionListener(e -> classifyFolder());
        skipFolderButton.addActionListener(e -> moveToNextFolder());
        prevFolderButton.addActionListener(e -> moveToPrevFolder());
        refreshButton.addActionListener(e -> refreshCurrentFolder());

        folderPathField.addActionListener(e -> openParentFolderFromField());

        copyFeedbackTimer.setRepeats(false);
        statusLabel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        statusLabel.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (currentArtworkId == null) return;
                StringSelection selection = new StringSelection(String.valueOf(currentArtworkId));
                clipboard().setContents(selection, null);
                if (copiedStatus == null) copiedStatus = statusLabel.getText();
                statusLabel.setText(message("gui.image-classifier.status.artwork-id.copied", currentArtworkId));
                copyFeedbackTimer.restart();
            }
        });

        targetFolderField.addActionListener(e -> updateRemarkLabel());
        targetFolderField.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            @Override public void insertUpdate(javax.swing.event.DocumentEvent e)  { updateRemarkLabel(); }
            @Override public void removeUpdate(javax.swing.event.DocumentEvent e)  { updateRemarkLabel(); }
            @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { updateRemarkLabel(); }
        });
    }

    Clipboard clipboard() {
        return Toolkit.getDefaultToolkit().getSystemClipboard();
    }

    private void cancelCopyFeedback() {
        copyFeedbackTimer.stop();
        copiedStatus = null;
    }

    // =========================================================================
    // 对话框
    // =========================================================================

    private void showSettingsDialog() {
        JDialog settingsDialog = new JDialog(this, message("gui.image-classifier.dialog.settings.title"), true);
        settingsDialog.setSize(600, 500);
        settingsDialog.setLocationRelativeTo(this);
        settingsDialog.setLayout(new BorderLayout(10, 10));

        JPanel mainPanel = new JPanel(new BorderLayout(10, 10));
        mainPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        // 用 JTabbedPane 的 clientProperty 在构建方法与保存 lambda 之间传递组件引用
        JTabbedPane tabbedPane = new JTabbedPane();
        tabbedPane.addTab(message("gui.image-classifier.tab.basic-settings"), buildBasicSettingsPanel(settingsDialog, tabbedPane));
        tabbedPane.addTab(message("gui.image-classifier.tab.target-folders"), buildTargetFoldersPanel(settingsDialog, tabbedPane));
        mainPanel.add(tabbedPane, BorderLayout.CENTER);

        JTextField defaultFolderField = (JTextField)  tabbedPane.getClientProperty("defaultFolderField");
        JCheckBox  showSkipCheckBox   = (JCheckBox)   tabbedPane.getClientProperty("showSkipCheckBox");
        JTextField serverUrlField     = (JTextField)  tabbedPane.getClientProperty("serverUrlField");
        javax.swing.table.DefaultTableModel tableModel =
                (javax.swing.table.DefaultTableModel) tabbedPane.getClientProperty("tableModel");

        JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton saveButton = new JButton(message("gui.button.save"));
        JButton cancelButton = new JButton(message("gui.image-classifier.button.cancel"));
        buttonPanel.add(saveButton);
        buttonPanel.add(cancelButton);
        mainPanel.add(buttonPanel, BorderLayout.SOUTH);

        saveButton.addActionListener(e -> {
            List<DesktopUiHost.ImageClassifierTarget> targets = new ArrayList<>();
            for (int i = 0; i < tableModel.getRowCount(); i++) {
                targets.add(new DesktopUiHost.ImageClassifierTarget(
                        stripTrailingSlash(tableModel.getValueAt(i, 1).toString()),
                        tableModel.getValueAt(i, 2).toString()
                ));
            }
            if (!saveConfig(new DesktopUiHost.ImageClassifierSettings(
                    stripTrailingSlash(defaultFolderField.getText().trim()),
                    showSkipCheckBox.isSelected(),
                    serverUrlField.getText().trim(),
                    targets
            ))) return;
            skipFolderButton.setVisible(showSkipCheckBox.isSelected());
            updateCategoriesPanel();
            remarkLabel.setText(targetFolderHint("gui.image-classifier.hint.number.range"));
            settingsDialog.dispose();
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.dialog.settings-saved.message"),
                    message("gui.dialog.info.title"),
                    JOptionPane.INFORMATION_MESSAGE
            );
        });

        cancelButton.addActionListener(e -> settingsDialog.dispose());

        settingsDialog.add(mainPanel);
        settingsDialog.setVisible(true);
    }

    /**
     * 构建「基本设置」选项卡，将组件引用存入 tabbedPane clientProperty 供保存 lambda 读取。
     */
    private JPanel buildBasicSettingsPanel(JDialog parent, JTabbedPane tabbedPane) {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.fill   = GridBagConstraints.HORIZONTAL;
        gbc.insets = new Insets(5, 5, 5, 5);

        // 默认文件夹
        gbc.gridx = 0; gbc.gridy = 0; gbc.weightx = 0.0;
        panel.add(new JLabel(message("gui.image-classifier.label.default-folder") + message("gui.punctuation.colon")), gbc);

        gbc.gridx = 1; gbc.weightx = 1.0;
        JTextField defaultFolderField = new JTextField(config.getProperty("default.folder", ""));
        panel.add(defaultFolderField, gbc);

        gbc.gridx = 2; gbc.weightx = 0.0;
        JButton browseBtn = new JButton(message("gui.button.browse"));
        panel.add(browseBtn, gbc);
        browseBtn.addActionListener(e -> {
            JFileChooser fc = new JFileChooser();
            fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            fc.setDialogTitle(message("gui.image-classifier.dialog.select-default-folder.title"));
            if (fc.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) {
                defaultFolderField.setText(fc.getSelectedFile().getAbsolutePath());
            }
        });

        // 显示跳过按钮
        gbc.gridx = 0; gbc.gridy = 1; gbc.weightx = 0.0;
        panel.add(new JLabel(message("gui.image-classifier.label.show-skip-button") + message("gui.punctuation.colon")), gbc);

        gbc.gridx = 1;
        JCheckBox showSkipCheckBox = new JCheckBox();
        showSkipCheckBox.setSelected(Boolean.parseBoolean(config.getProperty("show.skip.button", "false")));
        panel.add(showSkipCheckBox, gbc);

        // 服务器网址
        gbc.gridx = 0; gbc.gridy = 2; gbc.weightx = 0.0;
        panel.add(new JLabel(message("gui.image-classifier.label.server-url") + message("gui.punctuation.colon")), gbc);

        gbc.gridx = 1; gbc.gridwidth = 2; gbc.weightx = 1.0;
        JTextField serverUrlField = new JTextField(config.getProperty("server.url", ""));
        panel.add(serverUrlField, gbc);

        // 存入 tabbedPane，供 showSettingsDialog 的保存 lambda 读取
        tabbedPane.putClientProperty("defaultFolderField", defaultFolderField);
        tabbedPane.putClientProperty("showSkipCheckBox",   showSkipCheckBox);
        tabbedPane.putClientProperty("serverUrlField",     serverUrlField);

        return panel;
    }

    /**
     * 构建「目标文件夹」选项卡，tableModel 存入 JTabbedPane clientProperty 供外部读取。
     */
    private JPanel buildTargetFoldersPanel(JDialog parent, JTabbedPane tabbedPane) {
        JPanel panel = new JPanel(new BorderLayout(5, 5));

        String[] columnNames = {
                message("gui.image-classifier.table.column.number"),
                message("gui.image-classifier.table.column.path"),
                message("gui.image-classifier.table.column.remark")
        };
        Object[][] data = new Object[targetFolders.size()][3];
        for (int i = 0; i < targetFolders.size(); i++) {
            data[i][0] = i;
            data[i][1] = targetFolders.get(i);
            data[i][2] = folderRemarks.get(i);
        }

        javax.swing.table.DefaultTableModel tableModel = new javax.swing.table.DefaultTableModel(data, columnNames) {
            @Override
            public boolean isCellEditable(int row, int column) { return column != 0; }
        };
        tabbedPane.putClientProperty("tableModel", tableModel);

        JTable table = new JTable(tableModel);
        table.setFillsViewportHeight(true);
        table.getColumnModel().getColumn(0).setMaxWidth(50);
        table.getColumnModel().getColumn(1).setPreferredWidth(200);
        table.getColumnModel().getColumn(2).setPreferredWidth(150);
        panel.add(new JScrollPane(table), BorderLayout.CENTER);

        // 操作按钮
        JPanel btnPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JButton addBtn = new JButton(message("gui.image-classifier.button.add"));
        JButton editBtn = new JButton(message("gui.image-classifier.button.edit"));
        JButton deleteBtn = new JButton(message("gui.image-classifier.button.delete"));
        JButton moveUpBtn = new JButton(message("gui.image-classifier.button.move-up"));
        JButton moveDownBtn = new JButton(message("gui.image-classifier.button.move-down"));
        btnPanel.add(addBtn);
        btnPanel.add(editBtn);
        btnPanel.add(deleteBtn);
        btnPanel.add(moveUpBtn);
        btnPanel.add(moveDownBtn);
        panel.add(btnPanel, BorderLayout.SOUTH);

        addBtn.addActionListener(e -> showFolderEditDialog(parent, -1, tableModel));

        editBtn.addActionListener(e -> {
            int row = table.getSelectedRow();
            if (row >= 0) showFolderEditDialog(parent, row, tableModel);
            else JOptionPane.showMessageDialog(
                    parent,
                    message("gui.image-classifier.dialog.select-folder-before-edit.message"),
                    message("gui.dialog.info.title"),
                    JOptionPane.INFORMATION_MESSAGE
            );
        });

        deleteBtn.addActionListener(e -> {
            int row = table.getSelectedRow();
            if (row < 0) {
                JOptionPane.showMessageDialog(
                        parent,
                        message("gui.image-classifier.dialog.select-folder-before-delete.message"),
                        message("gui.dialog.info.title"),
                        JOptionPane.INFORMATION_MESSAGE
                );
                return;
            }
            if (JOptionPane.showConfirmDialog(
                    parent,
                    message("gui.image-classifier.dialog.confirm-delete-folder.message"),
                    message("gui.image-classifier.dialog.confirm-delete-folder.title"),
                    JOptionPane.YES_NO_OPTION
            ) == JOptionPane.YES_OPTION) {
                tableModel.removeRow(row);
                for (int i = 0; i < tableModel.getRowCount(); i++) tableModel.setValueAt(i, i, 0);
            }
        });

        moveUpBtn.addActionListener(e -> {
            int row = table.getSelectedRow();
            if (row <= 0) return;
            swapTableRows(tableModel, row, row - 1);
            table.setRowSelectionInterval(row - 1, row - 1);
        });

        moveDownBtn.addActionListener(e -> {
            int row = table.getSelectedRow();
            if (row < 0 || row >= tableModel.getRowCount() - 1) return;
            swapTableRows(tableModel, row, row + 1);
            table.setRowSelectionInterval(row + 1, row + 1);
        });

        return panel;
    }

    private void swapTableRows(javax.swing.table.DefaultTableModel model, int a, int b) {
        Object[] rowA = new Object[3];
        for (int i = 0; i < 3; i++) rowA[i] = model.getValueAt(a, i);
        for (int i = 0; i < 3; i++) model.setValueAt(model.getValueAt(b, i), a, i);
        for (int i = 0; i < 3; i++) model.setValueAt(rowA[i], b, i);
        model.setValueAt(a, a, 0);
        model.setValueAt(b, b, 0);
    }

    private void showFolderEditDialog(JDialog parent, int rowIndex, javax.swing.table.DefaultTableModel tableModel) {
        JDialog editDialog = new JDialog(
                parent,
                rowIndex < 0
                        ? message("gui.image-classifier.dialog.add-folder.title")
                        : message("gui.image-classifier.dialog.edit-folder.title"),
                true
        );
        editDialog.setSize(400, 200);
        editDialog.setLocationRelativeTo(parent);
        editDialog.setLayout(new BorderLayout(10, 10));

        JPanel mainPanel = new JPanel(new BorderLayout(10, 10));
        mainPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JPanel formPanel = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.fill   = GridBagConstraints.HORIZONTAL;
        gbc.insets = new Insets(5, 5, 5, 5);

        gbc.gridx = 0; gbc.gridy = 0; gbc.weightx = 0.0;
        formPanel.add(new JLabel(message("gui.image-classifier.label.folder-path") + message("gui.punctuation.colon")), gbc);
        gbc.gridx = 1; gbc.weightx = 1.0;
        JTextField pathField = new JTextField(20);
        if (rowIndex >= 0) pathField.setText(tableModel.getValueAt(rowIndex, 1).toString());
        formPanel.add(pathField, gbc);
        gbc.gridx = 2; gbc.weightx = 0.0;
        JButton browsePathButton = new JButton(message("gui.button.browse"));
        formPanel.add(browsePathButton, gbc);

        gbc.gridx = 0; gbc.gridy = 1;
        formPanel.add(new JLabel(message("gui.image-classifier.label.folder-remark") + message("gui.punctuation.colon")), gbc);
        gbc.gridx = 1; gbc.gridwidth = 2; gbc.weightx = 1.0;
        JTextField remarkField = new JTextField(20);
        if (rowIndex >= 0) remarkField.setText(tableModel.getValueAt(rowIndex, 2).toString());
        formPanel.add(remarkField, gbc);

        mainPanel.add(formPanel, BorderLayout.CENTER);

        JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton okButton = new JButton(message("gui.image-classifier.button.confirm"));
        JButton cancelButton = new JButton(message("gui.image-classifier.button.cancel"));
        buttonPanel.add(okButton);
        buttonPanel.add(cancelButton);
        mainPanel.add(buttonPanel, BorderLayout.SOUTH);

        editDialog.add(mainPanel);

        browsePathButton.addActionListener(e -> {
            JFileChooser fc = new JFileChooser();
            fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            fc.setDialogTitle(message("gui.image-classifier.dialog.select-target-folder.title"));
            if (fc.showOpenDialog(editDialog) == JFileChooser.APPROVE_OPTION) {
                pathField.setText(fc.getSelectedFile().getAbsolutePath());
            }
        });

        okButton.addActionListener(e -> {
            if (pathField.getText().trim().isEmpty()) {
                JOptionPane.showMessageDialog(
                        editDialog,
                        message("gui.image-classifier.validation.folder-path.required"),
                        message("gui.dialog.error.title"),
                        JOptionPane.ERROR_MESSAGE
                );
                return;
            }
            if (remarkField.getText().trim().isEmpty()) {
                JOptionPane.showMessageDialog(
                        editDialog,
                        message("gui.image-classifier.validation.folder-remark.required"),
                        message("gui.dialog.error.title"),
                        JOptionPane.ERROR_MESSAGE
                );
                return;
            }
            if (rowIndex < 0) {
                tableModel.addRow(new Object[]{tableModel.getRowCount(), pathField.getText().trim(), remarkField.getText().trim()});
            } else {
                tableModel.setValueAt(pathField.getText().trim(),   rowIndex, 1);
                tableModel.setValueAt(remarkField.getText().trim(), rowIndex, 2);
            }
            editDialog.dispose();
        });

        cancelButton.addActionListener(e -> editDialog.dispose());

        editDialog.setVisible(true);
    }

    // =========================================================================
    // 文件夹加载 & 导航
    // =========================================================================

    private void autoOpenDefaultFolder() {
        String defaultFolder = config.getProperty("default.folder", "").trim();
        if (!defaultFolder.isEmpty()) {
            File folder = new File(defaultFolder);
            if (SwingHost.host().isImageClassifierDirectory(folder.toPath())) {
                folderPathField.setText(defaultFolder);
                SwingUtilities.invokeLater(this::openParentFolderFromField);
            } else {
                log.warn(logMessage("gui.image-classifier.log.default-folder-invalid", defaultFolder));
            }
        }
    }

    private void openParentFolderFromField() {
        String folderPath = stripTrailingSlash(folderPathField.getText().trim());
        if (folderPath.isEmpty()) {
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.validation.folder-path.required"),
                    message("gui.dialog.info.title"),
                    JOptionPane.INFORMATION_MESSAGE
            );
            return;
        }
        File folder = new File(folderPath);
        if (!SwingHost.host().isImageClassifierDirectory(folder.toPath())) {
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.validation.folder-path.invalid"),
                    message("gui.dialog.error.title"),
                    JOptionPane.ERROR_MESSAGE
            );
            return;
        }
        parentFolder = folder;
        if (!loadSubFolders()) return;
        if (!subFolders.isEmpty()) {
            loadImagesFromCurrentFolder();
            updateThumbnails();
            updateStatus();
        } else {
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.validation.no-subfolders"),
                    message("gui.dialog.error.title"),
                    JOptionPane.ERROR_MESSAGE
            );
        }
    }

    private void browseParentFolder() {
        JFileChooser fc = new JFileChooser();
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setDialogTitle(message("gui.image-classifier.dialog.select-parent-folder.title"));
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            folderPathField.setText(fc.getSelectedFile().getAbsolutePath());
            openParentFolderFromField();
        }
    }

    private boolean loadSubFolders() {
        subFolders = List.of();
        currentFolderIndex = 0;
        clearCurrentFolder();
        try {
            subFolders = SwingHost.host().listImageClassifierFolders(parentFolder.toPath()).stream()
                    .map(java.nio.file.Path::toFile)
                    .toList();
            return true;
        } catch (IOException exception) {
            log.error(logMessage("gui.image-classifier.log.default-folder-invalid", parentFolder), exception);
            JOptionPane.showMessageDialog(
                    this,
                    exception.getMessage(),
                    message("gui.dialog.error.title"),
                    JOptionPane.ERROR_MESSAGE
            );
            return false;
        }
    }

    private void loadImagesFromCurrentFolder() {
        if (currentFolderIndex >= subFolders.size()) return;
        File currentFolder = subFolders.get(currentFolderIndex);
        try {
            currentImages = SwingHost.host().listImageClassifierImages(currentFolder.toPath()).stream()
                    .map(java.nio.file.Path::toFile)
                    .toList();
            currentGroupIndex = 0;
        } catch (IOException exception) {
            log.error(logMessage("gui.image-classifier.log.viewer-load-failed", exception.getMessage()), exception);
            currentImages = List.of();
        }
    }

    private void clearCurrentFolder() {
        currentImages = List.of();
        currentGroupIndex = 0;
        updateThumbnails();
        updateStatus();
    }

    private void moveToPrevFolder() {
        if (currentFolderIndex <= 0) return;
        int temp = currentFolderIndex;
        do {
            temp--;
        }while (temp >=0 && !SwingHost.host().isImageClassifierDirectory(subFolders.get(temp).toPath()));
        if (temp == -1) {
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.dialog.no-previous-folder.message"),
                    message("gui.dialog.error.title"),
                    JOptionPane.ERROR_MESSAGE
            );
            return;
        }
        currentFolderIndex = temp;
        loadImagesFromCurrentFolder();
        updateThumbnails();
        updateStatus();
    }

    private void moveToNextFolder() {
        if (currentFolderIndex >= subFolders.size()) return;
        File currentFolder  = subFolders.get(currentFolderIndex);
        try {
            SwingHost.host().deleteImageClassifierFolderIfEmpty(currentFolder.toPath());
        } catch (IOException exception) {
            log.debug(logMessage("gui.image-classifier.log.delete-residual-failed", currentFolder.getAbsolutePath()),
                    exception);
        }

        int temp = currentFolderIndex;
        do {
            temp++;
        }while (temp < subFolders.size()
                && !SwingHost.host().isImageClassifierDirectory(subFolders.get(temp).toPath()));

        currentFolderIndex = temp;
        if (currentFolderIndex < subFolders.size()) {
            loadImagesFromCurrentFolder();
            updateThumbnails();
            updateStatus();
        } else {
            clearCurrentFolder();
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.dialog.all-folders-complete.message"),
                    message("gui.image-classifier.dialog.all-folders-complete.title"),
                    JOptionPane.INFORMATION_MESSAGE
            );
            for (JLabel label : thumbnailLabels) {
                label.setText(message("gui.image-classifier.thumbnail.all-done"));
            }
            statusLabel.setText(message("gui.image-classifier.dialog.all-folders-complete.message"));
            statusLabel.setForeground(new Color(34, 139, 87));
        }
    }

    private void refreshCurrentFolder() {
        if (currentFolderIndex >= subFolders.size()) return;
        thumbnailManager.clearCache();
        loadImagesFromCurrentFolder();
        updateThumbnails();
        updateStatus();
    }

    // =========================================================================
    // 缩略图 & 导航按钮
    // =========================================================================

    private void updateThumbnails() {
        if (currentImages.isEmpty()) {
            thumbnailManager.prefetch(List.of(), 150, 150);
            for (JLabel label : thumbnailLabels) {
                thumbnailManager.clearThumbnail(label);
                label.setText(message("gui.image-classifier.thumbnail.empty"));
                label.setBorder(BorderFactory.createLineBorder(Color.GRAY, 1));
            }
            updateNavigationButtons();
            return;
        }

        int startIndex = currentGroupIndex * GROUP_SIZE;
        int endIndex   = Math.min(startIndex + GROUP_SIZE, currentImages.size());
        int thumbW = 150, thumbH = 150;

        for (int i = 0; i < GROUP_SIZE; i++) {
            int    imgIndex = startIndex + i;
            JLabel label    = thumbnailLabels[i];
            if (imgIndex < endIndex) {
                File   imageFile = currentImages.get(imgIndex);
                String fname     = imageFile.getName().toLowerCase();
                String badge     = fname.endsWith(".webp") ? message("gui.image-classifier.thumbnail.badge.animated") : null;
                label.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                thumbnailManager.loadThumbnail(imageFile, label, thumbW, thumbH, badge);
            } else {
                thumbnailManager.clearThumbnail(label);
                label.setText(message("gui.image-classifier.thumbnail.empty"));
                label.setCursor(Cursor.getDefaultCursor());
            }
            label.setBorder(BorderFactory.createLineBorder(Color.GRAY, 1));
        }

        int nextStart = (currentGroupIndex + 1) * GROUP_SIZE;
        if (nextStart < currentImages.size()) {
            thumbnailManager.prefetch(currentImages.subList(nextStart, Math.min(nextStart + GROUP_SIZE, currentImages.size())), thumbW, thumbH);
        } else {
            thumbnailManager.prefetch(List.of(), thumbW, thumbH);
        }

        updateNavigationButtons();
    }

    private void updateNavigationButtons() {
        boolean hasFolder = currentFolderIndex < subFolders.size();
        skipFolderButton.setEnabled(hasFolder);
        refreshButton.setEnabled(hasFolder);
        classifyButton.setEnabled(hasFolder && !currentImages.isEmpty());
        prevFolderButton.setEnabled(currentFolderIndex > 0);
        if (currentImages.isEmpty()) {
            prevGroupButton.setEnabled(false);
            nextGroupButton.setEnabled(false);
            return;
        }
        int totalGroups = (int) Math.ceil((double) currentImages.size() / GROUP_SIZE);
        prevGroupButton.setEnabled(currentGroupIndex > 0);
        nextGroupButton.setEnabled(currentGroupIndex < totalGroups - 1);
    }

    private void showPreviousGroup() {
        if (currentGroupIndex > 0) {
            currentGroupIndex--;
            updateThumbnails();
            updateStatus();
        }
    }

    private void showNextGroup() {
        int totalGroups = currentImages.isEmpty() ? 0 : (int) Math.ceil((double) currentImages.size() / GROUP_SIZE);
        if (currentGroupIndex < totalGroups - 1) {
            currentGroupIndex++;
            updateThumbnails();
            updateStatus();
        }
    }

    // =========================================================================
    // 状态栏更新
    // =========================================================================

    private void updateStatus() {
        cancelCopyFeedback();
        currentArtworkId = null;
        if (currentFolderIndex >= subFolders.size()) {
            artworkLoader.cancel();
            statusLabel.setText(message("gui.image-classifier.status.select-parent-folder"));
            statusLabel.setForeground(C_TEXT);
            setTitle(message("gui.tools.card.image-classifier.title"));
            return;
        }
        File currentFolder = subFolders.get(currentFolderIndex);
        int  totalGroups   = currentImages.isEmpty() ? 0 : (int) Math.ceil((double) currentImages.size() / GROUP_SIZE);

        statusLabel.setText(message(
                "gui.image-classifier.status.current-folder",
                currentFolder.getName(),
                currentImages.size(),
                currentGroupIndex + 1,
                totalGroups
        ));
        statusLabel.setForeground(C_TEXT);

        setTitle(message(
                "gui.image-classifier.title.remaining-folders",
                subFolders.size() - currentFolderIndex,
                currentImages.size()
        ));

        final int remainingFolders = subFolders.size() - currentFolderIndex;
        final int imageCount = currentImages.size();
        final DesktopUiHost.ImageClassifierServer server = serverStatus;
        artworkLoader.load(
                () -> SwingHost.host().resolveImageClassifierArtwork(currentFolder.toPath(), server),
                resolved -> {
                    currentArtworkId = resolved.map(DesktopUiHost.ImageClassifierArtwork::artworkId).orElse(null);
                    if (resolved.isEmpty()) return;
                    DesktopUiHost.ImageClassifierArtwork artwork = resolved.get();
                    if (artwork.title() != null && !artwork.title().isEmpty()) {
                        setTitle(message(
                                "gui.image-classifier.title.remaining-folders.with-artwork",
                                remainingFolders,
                                imageCount,
                                artwork.title()
                        ));
                    }
                    Integer xRestrict = artwork.xRestrict();
                    if (xRestrict != null && xRestrict == 2) {
                        statusLabel.setText(statusLabel.getText() + "   " + message("gui.image-classifier.status.tag.r18g"));
                        statusLabel.setForeground(C_DANGER);
                    } else if (xRestrict != null && xRestrict == 1) {
                        statusLabel.setText(statusLabel.getText() + "   " + message("gui.image-classifier.status.tag.r18"));
                        statusLabel.setForeground(C_DANGER);
                    } else if (xRestrict != null) {
                        statusLabel.setText(statusLabel.getText() + "   " + message("gui.image-classifier.status.tag.sfw"));
                        statusLabel.setForeground(new Color(34, 139, 87));
                    } else {
                        statusLabel.setText(statusLabel.getText() + "   " + message("gui.image-classifier.status.tag.unknown"));
                        statusLabel.setForeground(C_TEXT_MUTED);
                    }
                },
                error -> log.warn(
                        logMessage("gui.image-classifier.log.resolve-artwork-id-by-move-folder-failed", error.getMessage()),
                        error
                )
        );
    }

    private void updateRemarkLabel() {
        String input = targetFolderField.getText().trim();
        if (targetFolders.isEmpty() || input.isEmpty()) {
            remarkLabel.setText(targetFolderHint("gui.image-classifier.hint.number.range"));
            return;
        }
        try {
            int index = Integer.parseInt(input);
            remarkLabel.setText(index >= 0 && index < targetFolders.size()
                    ? folderRemarks.get(index)
                    : message("gui.image-classifier.validation.invalid-number.range", targetFolders.size() - 1));
        } catch (NumberFormatException ex) {
            remarkLabel.setText(message("gui.image-classifier.validation.invalid-number"));
        }
    }

    private String targetFolderHint(String rangeKey) {
        return targetFolders.isEmpty()
                ? message("gui.image-classifier.validation.target-folders-not-configured")
                : message(rangeKey, targetFolders.size() - 1);
    }

    // =========================================================================
    // 分类 & 移动
    // =========================================================================

    private void classifyFolder() {
        if (currentImages.isEmpty()) {
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.dialog.no-images-to-classify.message"),
                    message("gui.dialog.error.title"),
                    JOptionPane.ERROR_MESSAGE
            );
            return;
        }

        if (targetFolders.isEmpty()) {
            remarkLabel.setText(message("gui.image-classifier.validation.target-folders-not-configured"));
            targetFolderField.requestFocusInWindow();
            return;
        }

        String targetFolderNum = targetFolderField.getText().trim();
        if (targetFolderNum.isEmpty()) {
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.validation.target-folder-number.required"),
                    message("gui.dialog.error.title"),
                    JOptionPane.ERROR_MESSAGE
            );
            return;
        }

        int index;
        try {
            index = Integer.parseInt(targetFolderNum);
        } catch (NumberFormatException e) {
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.validation.target-folder-number.invalid"),
                    message("gui.dialog.error.title"),
                    JOptionPane.ERROR_MESSAGE
            );
            return;
        }

        if (index < 0 || index >= targetFolders.size()) {
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.validation.target-folder-number.range", targetFolders.size() - 1),
                    message("gui.dialog.error.title"),
                    JOptionPane.ERROR_MESSAGE
            );
            return;
        }

        File currentSubFolder = subFolders.get(currentFolderIndex);
        Long artworkId        = resolveArtworkId(currentSubFolder);
        if (artworkId == null) {
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.dialog.artwork-id-not-found.message", currentSubFolder.getName()),
                    message("gui.dialog.error.title"),
                    JOptionPane.ERROR_MESSAGE
            );
            return;
        }

        File targetFolder = new File(targetFolders.get(index));
        try {
            SwingHost.host().classifyImageFolder(
                    currentSubFolder.toPath(),
                    currentImages.stream().map(File::toPath).toList(),
                    artworkId,
                    targetFolder.toPath(),
                    serverStatus,
                    (detail, sourceFolder) -> JOptionPane.showConfirmDialog(
                            this,
                            message(
                                    "gui.image-classifier.dialog.delete-source-failed.message",
                                    detail,
                                    sourceFolder
                            ),
                            message("gui.image-classifier.dialog.delete-source-failed.title"),
                            JOptionPane.OK_CANCEL_OPTION,
                            JOptionPane.WARNING_MESSAGE
                    ) == JOptionPane.OK_OPTION);
            moveToNextFolder();

        } catch (IOException e) {
            JOptionPane.showMessageDialog(
                    this,
                    message("gui.image-classifier.dialog.move-files-failed.message", e.getMessage()),
                    message("gui.dialog.error.title"),
                    JOptionPane.ERROR_MESSAGE
            );
            loadImagesFromCurrentFolder();
            updateThumbnails();
        }
    }

    // =========================================================================
    // 服务器通信
    // =========================================================================

    private void checkServerStatus() {
        String serverUrl = config.getProperty("server.url", "");
        serverChecker.load(
                () -> SwingHost.host().checkImageClassifierServer(serverUrl),
                status -> {
                    serverChecker.close();
                    serverStatus = status;
                    if (status.available()) {
                        serverStatusLabel.setText(message("gui.image-classifier.server.ok"));
                        serverStatusLabel.setForeground(new Color(34, 139, 87));
                    } else {
                        serverStatusLabel.setText(message("gui.image-classifier.server.connect-failed"));
                        serverStatusLabel.setForeground(C_DANGER);
                    }
                },
                error -> {
                    serverChecker.close();
                    log.warn(
                            logMessage("gui.image-classifier.log.server-status-check-failed", error.getMessage()),
                            error
                    );
                    serverStatusLabel.setText(message("gui.image-classifier.server.connect-failed"));
                    serverStatusLabel.setForeground(C_DANGER);
                }
        );
    }

    // =========================================================================
    // 图片查看器
    // =========================================================================

    private void openImageViewer(int initialIndex) {
        if (currentImages.isEmpty()) return;
        List<File> viewerImages = currentImages;

        JDialog viewer = new JDialog(this, message("gui.image-classifier.dialog.image-viewer.title"), false);
        viewer.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        viewer.setSize(1100, 860);
        viewer.setLocationRelativeTo(this);
        viewer.setLayout(new BorderLayout());

        final int[] idx = {initialIndex};

        // ── 图片显示区 ──
        JLabel imageLabel = new JLabel(message("gui.image-classifier.thumbnail.loading"), JLabel.CENTER);
        imageLabel.setFont(new Font("微软雅黑", Font.PLAIN, 14));
        imageLabel.setForeground(new Color(180, 180, 180));
        imageLabel.setBackground(new Color(18, 18, 18));
        imageLabel.setOpaque(true);

        ClassifierTask<ImageIcon> loader = new ClassifierTask<>();
        viewer.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent event) {
                loader.close();
                imageLabel.setIcon(null);
            }

            @Override
            public void windowClosed(WindowEvent event) {
                loader.close();
                imageLabel.setIcon(null);
            }
        });

        JScrollPane scrollPane = new JScrollPane(imageLabel,
                JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        scrollPane.getViewport().setBackground(new Color(18, 18, 18));
        scrollPane.setBorder(null);

        // ── 底部导航栏 ──
        JPanel navPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 14, 8));
        navPanel.setBackground(C_PANEL);
        navPanel.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, C_BORDER));

        JButton prevBtn = styledButton(message("gui.image-classifier.button.prev-image"), C_NEUTRAL);
        JButton nextBtn = styledButton(message("gui.image-classifier.button.next-image"), C_NEUTRAL);
        prevBtn.setPreferredSize(new Dimension(110, 34));
        nextBtn.setPreferredSize(new Dimension(110, 34));

        JLabel pageLabel = new JLabel();
        pageLabel.setFont(new Font("微软雅黑", Font.BOLD, 14));
        pageLabel.setForeground(C_TEXT);
        pageLabel.setPreferredSize(new Dimension(130, 34));
        pageLabel.setHorizontalAlignment(SwingConstants.CENTER);

        JLabel fileNameLabel = new JLabel();
        fileNameLabel.setFont(new Font("微软雅黑", Font.PLAIN, 12));
        fileNameLabel.setForeground(C_TEXT_MUTED);

        navPanel.add(prevBtn);
        navPanel.add(pageLabel);
        navPanel.add(nextBtn);
        navPanel.add(Box.createHorizontalStrut(16));
        navPanel.add(fileNameLabel);

        viewer.add(scrollPane, BorderLayout.CENTER);
        viewer.add(navPanel,   BorderLayout.SOUTH);

        // ── 加载图片（必须在 EDT 调用）──
        Runnable loadImage = () -> {
            if (!viewer.isDisplayable()) return;
            File imgFile = viewerImages.get(idx[0]);

            viewer.setTitle(message("gui.image-classifier.dialog.image-viewer.page-title", idx[0] + 1, viewerImages.size(), imgFile.getName()));
            pageLabel.setText(message("gui.image-classifier.dialog.image-viewer.page-label", idx[0] + 1, viewerImages.size()));
            fileNameLabel.setText(imgFile.getName());
            prevBtn.setEnabled(idx[0] > 0);
            nextBtn.setEnabled(idx[0] < viewerImages.size() - 1);
            imageLabel.setText(message("gui.image-classifier.thumbnail.loading"));
            imageLabel.setIcon(null);

            // WebP 动图：Java ImageIO 不支持 webp，改用伴随的 _thumb.jpg（第一帧原始分辨率）
            File resolvedFile = imgFile;
            if (imgFile.getName().toLowerCase().endsWith(".webp")) {
                String base = imgFile.getName().substring(0, imgFile.getName().lastIndexOf('.'));
                File thumbJpg = new File(imgFile.getParent(), base + "_thumb.jpg");
                if (thumbJpg.exists()) resolvedFile = thumbJpg;
            }
            final File loadFile = resolvedFile;
            final Dimension vpSize = scrollPane.getViewport().getSize();
            final int vpW = vpSize.width  > 100 ? vpSize.width  : 1060;
            final int vpH = vpSize.height > 100 ? vpSize.height : 760;

            loader.load(
                    () -> new ImageIcon(ThumbnailManager.getThumbnail(loadFile, vpW, vpH)),
                    icon -> {
                        if (!viewer.isDisplayable()) return;
                        imageLabel.setIcon(icon);
                        imageLabel.setText("");
                        // 滚动回顶部
                        scrollPane.getViewport().setViewPosition(new Point(0, 0));
                    },
                    ex -> {
                        if (!viewer.isDisplayable()) return;
                        log.error(logMessage("gui.image-classifier.log.viewer-load-failed", ex.getMessage()));
                        imageLabel.setIcon(null);
                        imageLabel.setText(message("gui.image-classifier.thumbnail.viewer-load-failed", ex.getMessage()));
                    }
            );
        };

        prevBtn.addActionListener(e -> { if (idx[0] > 0) { idx[0]--; loadImage.run(); } });
        nextBtn.addActionListener(e -> { if (idx[0] < viewerImages.size() - 1) { idx[0]++; loadImage.run(); } });

        // 键盘左右键翻页
        KeyStroke left  = KeyStroke.getKeyStroke(KeyEvent.VK_LEFT,  0);
        KeyStroke right = KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0);
        viewer.getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(left,  "prev");
        viewer.getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(right, "next");
        viewer.getRootPane().getActionMap().put("prev", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { if (prevBtn.isEnabled()) prevBtn.doClick(); }
        });
        viewer.getRootPane().getActionMap().put("next", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { if (nextBtn.isEnabled()) nextBtn.doClick(); }
        });

        viewer.setVisible(true);
        // invokeLater 确保对话框完成布局后再加载，viewport 尺寸才准确
        SwingUtilities.invokeLater(loadImage);
    }

    // =========================================================================
    // 工具方法
    // =========================================================================

    /**
     * 从文件夹名解析作品 ID。
     * 优先通过 move_folder 反查（覆盖序号目录及多次移动场景），
     * 回退到文件夹名本身即作品 ID（原始下载目录，如 137315774）。
     */
    private Long resolveArtworkId(File folder) {
        return SwingHost.host().resolveImageClassifierArtwork(folder.toPath(), serverStatus)
                .map(DesktopUiHost.ImageClassifierArtwork::artworkId)
                .orElse(null);
    }

    private static String message(String code, Object... args) {
        return GuiMessages.get(code, args);
    }

    private static String logMessage(String code, Object... args) {
        return SwingHost.host().message(code, args);
    }

    private static String stripTrailingSlash(String path) {
        return SwingHost.host().stripTrailingPathSeparators(path);
    }
}
