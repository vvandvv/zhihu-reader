package com.github.newnovicechen.zhihureader.toolWindow;

import com.intellij.ide.BrowserUtil;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import com.intellij.ui.jcef.JBCefApp;
import com.intellij.ui.jcef.JBCefBrowser;
import com.intellij.ui.jcef.JBCefBrowserBase;
import com.intellij.ui.jcef.JBCefJSQuery;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.handler.CefDisplayHandlerAdapter;
import org.cef.handler.CefLifeSpanHandlerAdapter;
import org.cef.handler.CefLoadHandlerAdapter;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.awt.*;
import java.awt.geom.Line2D;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;

/**
 * 知乎侧边栏：上方是内容流，点开内容在下方分屏里以新 tab 打开，关闭 tab 回到纯列表。
 * 登录态、接口签名、评论与回复都由网页自身处理，插件不直连任何知乎接口。
 */
public final class ZhihuToolWindowFactory implements ToolWindowFactory {

    private static final String BASE = "https://www.zhihu.com";

    /**
     * 页面改写：隐藏知乎左侧「首页 / 圈子 / 专栏」快速跳转抽屉。
     * 抽屉是 root 下的 aside，当前 class 为 css-txb60n（知乎用哈希类名，可能随版本变），
     * 所以先按已知类名隐藏，再兜底隐藏「含多个这些关键词的 aside」；
     * 页面是单页应用，用 MutationObserver 兜住后续局部刷新。
     */
    /** 隐藏抽屉的样式规则（-txb60n 是知乎当前的哈希类名） */
    private static final String PAGE_CSS = "aside.css-txb60n,aside[class*=\"css-txb60n\"]{display:none!important;}";

    /**
     * 页面一开头就注入样式：轮询等 &lt;head&gt; 出现后立刻插入 style，
     * 让抽屉在首帧就不出现，避免「先显示再被隐藏」的闪烁。
     */
    private static final String EARLY_JS = "(function(){"
            + "var n=0,t=setInterval(function(){"
            + "n++;"
            + "try{"
            + "var h=document.head||document.documentElement;"
            + "if(h&&!document.getElementById('__zhq_st')){"
            + "var st=document.createElement('style');st.id='__zhq_st';"
            + "st.textContent='" + PAGE_CSS + "';"
            + "h.appendChild(st);clearInterval(t);"
            + "}"
            + "if(n>400){clearInterval(t);}"
            + "}catch(e){clearInterval(t);}"
            + "},10);})();";

    private static final String TWEAK_JS = "(function(){"
            + "if(!window.__zhqTweak){window.__zhqTweak=1;"
            + "var st=document.createElement('style');st.id='__zhq_st';"
            + "st.textContent='" + PAGE_CSS + "';"
            + "(document.head||document.documentElement).appendChild(st);}"
            + "var keys=['首页','圈子','专栏'];"
            + "function hide(){"
            + "var all=document.querySelectorAll('aside');"
            + "for(var i=0;i<all.length;i++){"
            + "var e=all[i];"
            + "var t=(e.innerText||'').replace(/\\s/g,''),c=0;"
            + "for(var k=0;k<keys.length;k++){if(t.indexOf(keys[k])>=0){c++;}}"
            + "if(c>=2){e.style.setProperty('display','none','important');}"
            + "}"
            + "}"
            + "hide();"
            + "if(!window.__zhqObs){window.__zhqObs=new MutationObserver(function(){"
            + "if(window.__zhqT){return;}window.__zhqT=setTimeout(function(){window.__zhqT=0;hide();},300);"
            + "});window.__zhqObs.observe(document.documentElement,{childList:true,subtree:true});}"
            + "})();";

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        Content content;
        if (JBCefApp.isSupported()) {
            ZhihuPanel panel = new ZhihuPanel();
            content = ContentFactory.getInstance().createContent(panel.getRoot(), "", false);
            content.setDisposer(panel);
        } else {
            content = ContentFactory.getInstance().createContent(unsupported(), "", false);
        }
        toolWindow.getContentManager().addContent(content);
    }

    private static JComponent unsupported() {
        JPanel p = new JPanel(new BorderLayout());
        p.add(new JLabel("<html><body style='padding:14px'>"
                + "当前 IDE 没有可用的 JCEF 内核，无法内嵌知乎页面。<br><br>"
                + "请使用 IDE 自带的 JetBrains Runtime 启动。"
                + "</body></html>"), BorderLayout.NORTH);
        return p;
    }

    /** 列表 + 下方详情分屏 */
    static final class ZhihuPanel implements Disposable {

        private static final int MAX_TABS = 20;
        private static final String ZOOM_KEY = "zhihu.reader.zoom";
        private static final double MIN_ZOOM = -3.0;
        private static final double MAX_ZOOM = 0.0;

        private final JBCefBrowser list = new JBCefBrowser(BASE + "/follow");
        private final JPanel tabRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 3, 2));
        private final JPanel cardHost = new JPanel(new CardLayout());
        private final JPanel tabHost = new JPanel(new BorderLayout());
        private DetailPane selected;
        private int tabSeq;
        private final JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT);
        private final JPanel root = new JPanel(new BorderLayout());
        private final List<JBCefBrowser> browsers = new ArrayList<>();
        private final List<JBCefJSQuery> queries = new ArrayList<>();
        private double zoom = loadZoom();

        ZhihuPanel() {
            browsers.add(list);

            split.setTopComponent(list.getComponent());
            tabRow.setBorder(BorderFactory.createEmptyBorder(4, 4, 3, 4));
            tabHost.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, JBColor.border()));
            JBScrollPane tabScroll = new JBScrollPane(tabRow,
                    ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER,
                    ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED);
            tabScroll.setBorder(BorderFactory.createEmptyBorder());
            tabScroll.getHorizontalScrollBar().setPreferredSize(new Dimension(0, 7));
            tabScroll.getHorizontalScrollBar().setUnitIncrement(20);
            tabHost.add(tabScroll, BorderLayout.NORTH);
            tabHost.add(cardHost, BorderLayout.CENTER);
            tabHost.setVisible(false);
            split.setBottomComponent(tabHost);
            split.setResizeWeight(1.0);
            split.setContinuousLayout(false);
            split.setBorder(null);
            split.setDividerSize(0);

            root.add(buildBar(), BorderLayout.NORTH);
            root.add(split, BorderLayout.CENTER);
            // 面板再窄就会把网页内容挤掉，给一个下限
            Dimension min = new Dimension(340, 0);
            root.setMinimumSize(min);
            split.setMinimumSize(min);
            list.getComponent().setMinimumSize(min);

            hook(list);
        }

        JComponent getRoot() {
            return root;
        }

        private static double loadZoom() {
            String v = PropertiesComponent.getInstance().getValue(ZOOM_KEY);
            if (v != null) {
                try {
                    return Double.parseDouble(v);
                } catch (NumberFormatException ignored) {
                    // 落回默认值
                }
            }
            return -1.2;
        }

        private void saveZoom() {
            PropertiesComponent.getInstance().setValue(ZOOM_KEY, Double.toString(zoom));
        }

        private void zoomBy(double delta) {
            zoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom + delta));
            saveZoom();
            for (JBCefBrowser b : browsers) {
                applyZoom(b);
            }
        }

        private void applyZoom(JBCefBrowser b) {
            CefBrowser c = b.getCefBrowser();
            if (c != null) {
                c.setZoomLevel(zoom);
            }
        }

        private JComponent buildBar() {
            JPanel row = row();
            row.add(pill("←", "后退", () -> {
                CefBrowser c = list.getCefBrowser();
                if (c != null && c.canGoBack()) {
                    c.goBack();
                }
            }));
            row.add(pill("→", "前进", () -> {
                CefBrowser c = list.getCefBrowser();
                if (c != null && c.canGoForward()) {
                    c.goForward();
                }
            }));
            row.add(pill("关注", "关注页", () -> list.loadURL(BASE + "/follow")));
            row.add(pill("推荐", "推荐页", () -> list.loadURL(BASE + "/")));
            row.add(pill("热榜", "热榜", () -> list.loadURL(BASE + "/hot")));
            row.add(pill("收藏", "我的收藏", () -> list.loadURL(BASE + "/collections")));
            row.add(pill("消息", "消息", () -> list.loadURL(BASE + "/notifications")));
            row.add(pill("刷新", "刷新", () -> {
                CefBrowser c = list.getCefBrowser();
                if (c != null) {
                    c.reload();
                }
            }));
            row.add(pill("A-", "缩小", () -> zoomBy(-0.5)));
            row.add(pill("A+", "放大", () -> zoomBy(0.5)));
            row.add(pill("↗", "在浏览器中打开", () -> {
                CefBrowser c = list.getCefBrowser();
                if (c != null) {
                    BrowserUtil.browse(c.getURL());
                }
            }));

            // 胶囊排成一行，面板放不下时横向滚动，不换行也不裁掉
            JBScrollPane sp = new JBScrollPane(row,
                    ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER,
                    ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED);
            sp.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border()));
            sp.getHorizontalScrollBar().setPreferredSize(new Dimension(0, 7));
            sp.getHorizontalScrollBar().setUnitIncrement(20);
            return sp;
        }

        private static JPanel row() {
            JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 3, 2));
            p.setAlignmentX(Component.LEFT_ALIGNMENT);
            return p;
        }

        private static JButton pill(String text, String tooltip, Runnable action) {
            PillButton b = new PillButton(text, tooltip);
            b.addActionListener(e -> action.run());
            return b;
        }

        /** 拦截站内内容链接，转到下方分屏；页面每次加载完都重新注入并校准缩放 */
        private void hook(JBCefBrowser browser) {
            JBCefJSQuery query = JBCefJSQuery.create((JBCefBrowserBase) browser);
            query.addHandler(url -> {
                if (url != null && !url.isEmpty()) {
                    openDetail(url);
                }
                return null;
            });
            queries.add(query);

            final String js = hookScript(query.inject("h"));

            CefBrowser cef = browser.getCefBrowser();
            if (cef == null) {
                return;
            }
            browser.getJBCefClient().addLoadHandler(new CefLoadHandlerAdapter() {
                @Override
                public void onLoadStart(CefBrowser cb, CefFrame frame, org.cef.network.CefRequest.TransitionType type) {
                    // 尽量早地把隐藏样式塞进新文档，避免抽屉先闪一下
                    cb.executeJavaScript(EARLY_JS, cb.getURL(), 0);
                }

                @Override
                public void onLoadEnd(CefBrowser cb, CefFrame frame, int httpStatusCode) {
                    applyZoom(browser);
                    cb.executeJavaScript(js, cb.getURL(), 0);
                    cb.executeJavaScript(TWEAK_JS, cb.getURL(), 0);
                }
            }, cef);

            browser.getJBCefClient().addDisplayHandler(new CefDisplayHandlerAdapter() {
                @Override
                public void onTitleChange(CefBrowser cb, String title) {
                    SwingUtilities.invokeLater(() -> updateTitle(cb, title));
                }
            }, cef);

            // 页面里 target=_blank / window.open 的链接一律不弹独立窗口：
            // 能识别成知乎内容就按 tab 打开，否则直接丢弃
            browser.getJBCefClient().addLifeSpanHandler(new CefLifeSpanHandlerAdapter() {
                @Override
                public boolean onBeforePopup(CefBrowser cb, CefFrame frame, String targetUrl, String targetFrameName) {
                    if (targetUrl != null && targetUrl.contains("zhihu.com/")) {
                        openDetail(targetUrl);
                    }
                    return true;
                }
            }, cef);

            applyZoom(browser);

            // 详情 tab 是「先 new JBCefBrowser(url) 再挂 hook」，可能挂载时页面已经加载完，
            // 错过 onLoadEnd；这里补一次注入（脚本本身幂等，重复执行无副作用）
            final String current = cef.getURL();
            if (current != null && (current.startsWith("http:") || current.startsWith("https:"))) {
                cef.executeJavaScript(js, current, 0);
                cef.executeJavaScript(TWEAK_JS, current, 0);
            }
        }

        private static String hookScript(String openExpr) {
            return "(function(){"
                    + "if(window.__zhq) return; window.__zhq=1;"
                    + "document.addEventListener('click',function(e){"
                    + "var t=e.target; var a=t&&t.closest?t.closest('a'):null; if(!a) return;"
                    + "var h=a.href||''; if(h.indexOf('zhihu.com/')<0) return;"
                    + "if(!/^https?:/i.test(h)) return;"
                    + "if(!/zhihu\\.com\\/(question|answer|p|pin|zvideo|people|collection)(\\/|$)/.test(h)) return;"
                    + "e.preventDefault(); e.stopPropagation();"
                    + openExpr + ";"
                    + "},true);})();";
        }

        private void openDetail(String url) {
            SwingUtilities.invokeLater(() -> {
                for (DetailPane p : panes()) {
                    if (p.url.equals(url)) {
                        select(p);
                        expand();
                        return;
                    }
                }
                while (panes().size() >= capacity()) {
                    List<DetailPane> all = panes();
                    closeTab(all.get(all.size() - 1));
                }
                DetailPane dp = new DetailPane(this, url);
                dp.cardKey = "tab" + (++tabSeq);
                dp.pill = new TabPill(this, dp);
                tabRow.add(dp.pill, 0);
                cardHost.add(dp, dp.cardKey);
                browsers.add(dp.browser);
                tabRow.revalidate();
                tabRow.repaint();
                select(dp);
                expand();
            });
        }

        /** 一排能放下的 tab 个数：按当前面板宽度估算，最少 4 个，最多 MAX_TABS */
        private int capacity() {
            int avail = tabHost.getWidth() - 16;
            if (avail <= 0) {
                avail = root.getWidth() - 16;
            }
            if (avail <= 0) {
                return 6;
            }
            return Math.max(4, Math.min(MAX_TABS, avail / 36));
        }

        List<DetailPane> panes() {
            List<DetailPane> out = new ArrayList<>();
            for (Component c : tabRow.getComponents()) {
                if (c instanceof TabPill) {
                    out.add(((TabPill) c).pane);
                }
            }
            return out;
        }

        DetailPane selectedPane() {
            return selected;
        }

        void select(DetailPane dp) {
            ((CardLayout) cardHost.getLayout()).show(cardHost, dp.cardKey);
            selected = dp;
            Component page = dp.browser.getComponent();
            page.invalidate();
            cardHost.validate();
            page.repaint();
            SwingUtilities.invokeLater(page::repaint);
            tabRow.repaint();
        }

        void closeTab(DetailPane dp) {
            int i = panes().indexOf(dp);
            if (i < 0) {
                return;
            }
            tabRow.remove(dp.pill);
            cardHost.remove(dp);
            browsers.remove(dp.browser);
            dp.browser.dispose();
            List<DetailPane> left = panes();
            tabRow.revalidate();
            tabRow.repaint();
            if (left.isEmpty()) {
                selected = null;
                collapse();
            } else {
                select(left.get(Math.min(i, left.size() - 1)));
            }
        }

        private void expand() {
            if (!tabHost.isVisible()) {
                tabHost.setVisible(true);
                split.setDividerSize(5);
            }
            SwingUtilities.invokeLater(() -> {
                int h = split.getHeight();
                if (h > 200) {
                    split.setDividerLocation((int) (h * 0.5));
                }
            });
        }

        private void collapse() {
            tabHost.setVisible(false);
            split.setDividerSize(0);
            SwingUtilities.invokeLater(() -> split.setDividerLocation(1.0));
        }

        private void updateTitle(CefBrowser cb, String title) {
            for (DetailPane dp : panes()) {
                if (dp.browser.getCefBrowser() == cb) {
                    dp.setTitle(title);
                    String t = DetailPane.stripPrefix(title);
                    dp.pill.setToolTipText(t.isEmpty() ? dp.url : t);
                    dp.pill.refresh();
                    return;
                }
            }
        }

        @Override
        public void dispose() {
            for (JBCefJSQuery q : queries) {
                q.dispose();
            }
            for (JBCefBrowser b : browsers) {
                b.dispose();
            }
            queries.clear();
            browsers.clear();
        }
    }

    /** 下方分屏里的一个详情 tab：tab 标题就是「首字 ×」 */
    static final class DetailPane extends JPanel {

        final String url;
        final JBCefBrowser browser;
        TabPill pill;
        String cardKey;
        String head;

        DetailPane(ZhihuPanel owner, String url) {
            super(new BorderLayout());
            this.url = url;
            this.browser = new JBCefBrowser(url);
            this.head = "…";

            add(browser.getComponent(), BorderLayout.CENTER);
            owner.hook(browser);
        }

        void setTitle(String title) {
            head = pickChar(title, head);
        }

        /** 去掉标题前面的「(1 封私信 / 80 条消息)」这类括号前缀，只留正文标题 */
        static String stripPrefix(String title) {
            String s = title == null ? "" : title.trim();
            String prev;
            do {
                prev = s;
                s = s.replaceFirst("^[（(\\[【][^）)\\]】]*[）)\\]】]\\s*", "");
            } while (!s.equals(prev));
            return s;
        }

        /** 从页面标题里取一个可读的字：去掉前缀后取第一个汉字，退而取字母数字 */
        private static String pickChar(String title, String fallback) {
            String t = stripPrefix(title);
            for (int i = 0; i < t.length(); i++) {
                char c = t.charAt(i);
                if (c >= 0x4E00 && c <= 0x9FFF) {
                    return String.valueOf(c);
                }
            }
            for (int i = 0; i < t.length(); i++) {
                char c = t.charAt(i);
                if (Character.isLetterOrDigit(c)) {
                    return String.valueOf(Character.toUpperCase(c));
                }
            }
            return fallback;
        }

    }

    /** 详情 tab 的标签：带边框的小胶囊，左边首字，右边红色圆形 × */
    static final class TabPill extends JComponent {

        private static final int H = 18;
        private static final int DOT = 11;
        private static final JBColor BG = new JBColor(new Color(0xF5F7F9), new Color(0x33363A));
        private static final JBColor BG_HOVER = new JBColor(new Color(0xE9EDF1), new Color(0x3D4145));
        private static final JBColor BG_ON = new JBColor(new Color(0xE2EEFB), new Color(0x2C4562));
        private static final JBColor BORDER_ON = new JBColor(new Color(0x7FB2E5), new Color(0x5A8FC7));
        private static final Color RED = new Color(0xFF5F57);
        private static final Color RED_X = new Color(0x4D0F0B);

        private final ZhihuPanel owner;
        final DetailPane pane;
        private boolean hover;

        TabPill(ZhihuPanel owner, DetailPane pane) {
            this.owner = owner;
            this.pane = pane;
            setFont(new JLabel().getFont().deriveFont(Font.PLAIN, 11f));
            setToolTipText(pane.url);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setPreferredSize(new Dimension(width(), H));
            addMouseListener(new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    if (e.getX() >= getWidth() - DOT - 6) {
                        owner.closeTab(pane);
                    } else {
                        owner.select(pane);
                    }
                }

                @Override
                public void mouseEntered(MouseEvent e) {
                    hover = true;
                    repaint();
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    hover = false;
                    repaint();
                }
            });
        }

        private int width() {
            FontMetrics fm = getFontMetrics(getFont());
            String t = pane.head == null || pane.head.isEmpty() ? "知" : pane.head;
            return 6 + fm.stringWidth(t) + 5 + DOT + 5;
        }

        /** 标题变化后重算宽度 */
        void refresh() {
            Dimension d = new Dimension(width(), H);
            setPreferredSize(d);
            setMinimumSize(d);
            revalidate();
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth();
            int h = getHeight();
            int arc = h;
            boolean on = owner.selectedPane() == pane;

            g2.setColor(on ? BG_ON : hover ? BG_HOVER : BG);
            g2.fillRoundRect(0, 0, w - 1, h - 1, arc, arc);
            g2.setColor(on ? BORDER_ON : JBColor.border());
            g2.drawRoundRect(0, 0, w - 1, h - 1, arc, arc);

            FontMetrics fm = g2.getFontMetrics(getFont());
            String t = pane.head == null || pane.head.isEmpty() ? "知" : pane.head;
            g2.setColor(JBColor.foreground());
            g2.drawString(t, 6, (h + fm.getAscent() - fm.getDescent()) / 2);

            int dx = w - DOT - 5;
            int dy = (h - DOT) / 2;
            g2.setColor(RED);
            g2.fillOval(dx, dy, DOT, DOT);
            // 苹果风格：圆内用两条斜线画 ×，几何居中，不受字体基线影响
            double cx = dx + DOT / 2.0;
            double cy = dy + DOT / 2.0;
            double r = DOT * 0.26;
            g2.setColor(RED_X);
            g2.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.draw(new Line2D.Double(cx - r, cy - r, cx + r, cy + r));
            g2.draw(new Line2D.Double(cx - r, cy + r, cx + r, cy - r));
            g2.dispose();
        }
    }

    /** 胶囊按钮：比图标略大的小圆角块，自绘以保证在任意缩放/主题下尺寸一致 */
    static final class PillButton extends JButton {

        private static final int HEIGHT = 15;
        private static final int PAD_X = 6;
        private static final JBColor BG = new JBColor(new Color(0xF0F2F4), new Color(0x3B3D40));
        private static final JBColor BG_HOVER = new JBColor(new Color(0xE1E5EA), new Color(0x4A4D51));
        private static final JBColor BG_PRESS = new JBColor(new Color(0xD2D8DE), new Color(0x55595D));

        PillButton(String text, String tooltip) {
            super(text);
            setFocusable(false);
            setToolTipText(tooltip);
            setFont(getFont().deriveFont(Font.PLAIN, 9f));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setBorder(BorderFactory.createEmptyBorder());
            setContentAreaFilled(false);
            setOpaque(false);
            Dimension d = new Dimension(getFontMetrics(getFont()).stringWidth(text) + PAD_X * 2, HEIGHT);
            setPreferredSize(d);
            setMinimumSize(d);
            setMaximumSize(d);
            getModel().addChangeListener(e -> repaint());
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth();
            int h = getHeight();
            int arc = h;
            ButtonModel m = getModel();
            g2.setColor(m.isPressed() && m.isArmed() ? BG_PRESS : m.isRollover() ? BG_HOVER : BG);
            g2.fillRoundRect(0, 0, w - 1, h - 1, arc, arc);
            g2.setColor(JBColor.border());
            g2.drawRoundRect(0, 0, w - 1, h - 1, arc, arc);

            g2.setColor(getForeground());
            FontMetrics fm = g2.getFontMetrics(getFont());
            String t = getText();
            int x = Math.max(0, (w - fm.stringWidth(t)) / 2);
            int y = (h + fm.getAscent() - fm.getDescent()) / 2;
            g2.drawString(t, x, y);
            g2.dispose();
        }
    }

}
