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
import org.cef.handler.CefLoadHandlerAdapter;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.awt.*;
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

        private static final int MAX_TABS = 6;
        private static final String ZOOM_KEY = "zhihu.reader.zoom";
        private static final double MIN_ZOOM = -3.0;
        private static final double MAX_ZOOM = 0.0;

        private final JBCefBrowser list = new JBCefBrowser(BASE + "/follow");
        private final JTabbedPane tabs = new JTabbedPane(JTabbedPane.TOP);
        private final JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT);
        private final JPanel root = new JPanel(new BorderLayout());
        private final List<JBCefBrowser> browsers = new ArrayList<>();
        private final List<JBCefJSQuery> queries = new ArrayList<>();
        private double zoom = loadZoom();

        ZhihuPanel() {
            browsers.add(list);

            split.setTopComponent(list.getComponent());
            split.setBottomComponent(tabs);
            split.setResizeWeight(1.0);
            split.setContinuousLayout(false);
            split.setBorder(null);
            split.setDividerSize(0);
            tabs.setVisible(false);
            tabs.setTabLayoutPolicy(JTabbedPane.SCROLL_TAB_LAYOUT);
            // 让 tab 条和下方网页内容有明显分界
            tabs.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, JBColor.border()));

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
                for (int i = 0; i < tabs.getTabCount(); i++) {
                    Component c = tabs.getComponentAt(i);
                    if (c instanceof DetailPane && ((DetailPane) c).url.equals(url)) {
                        tabs.setSelectedIndex(i);
                        expand();
                        return;
                    }
                }
                while (tabs.getTabCount() >= MAX_TABS) {
                    closeTab(tabs.getComponentAt(0));
                }
                DetailPane dp = new DetailPane(this, url);
                tabs.addTab("", dp);
                tabs.setTabComponentAt(tabs.getTabCount() - 1, dp.getHeader());
                tabs.setSelectedComponent(dp);
                browsers.add(dp.browser);
                expand();
            });
        }

        private void closeTab(Component c) {
            int i = tabs.indexOfComponent(c);
            if (i < 0) {
                return;
            }
            if (c instanceof DetailPane) {
                DetailPane dp = (DetailPane) c;
                browsers.remove(dp.browser);
                dp.browser.dispose();
            }
            tabs.remove(i);
            if (tabs.getTabCount() == 0) {
                collapse();
            }
        }

        private void expand() {
            if (!tabs.isVisible()) {
                tabs.setVisible(true);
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
            tabs.setVisible(false);
            split.setDividerSize(0);
            SwingUtilities.invokeLater(() -> split.setDividerLocation(1.0));
        }

        private void updateTitle(CefBrowser cb, String title) {
            for (int i = 0; i < tabs.getTabCount(); i++) {
                Component c = tabs.getComponentAt(i);
                if (c instanceof DetailPane && ((DetailPane) c).browser.getCefBrowser() == cb) {
                    ((DetailPane) c).setTitle(title);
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

    /** 下方分屏里的一个详情 tab：一个「首字胶囊 + ×」的 tab 头 */
    static final class DetailPane extends JPanel {

        final String url;
        final JBCefBrowser browser;
        private final TabHeader header;

        DetailPane(ZhihuPanel owner, String url) {
            super(new BorderLayout());
            this.url = url;
            this.browser = new JBCefBrowser(url);

            header = new TabHeader(firstChar(url), url, () -> owner.closeTab(DetailPane.this));

            add(browser.getComponent(), BorderLayout.CENTER);
            owner.hook(browser);
        }

        JComponent getHeader() {
            return header;
        }

        void setTitle(String title) {
            String t = title == null ? "" : title.trim();
            header.setTitle(t.isEmpty() ? url : t);
        }

        private static String firstChar(String url) {
            String s = url.replaceFirst("^https?://(www\\.)?zhihu\\.com/", "");
            if (s.isEmpty()) {
                return "知";
            }
            char c = s.charAt(0);
            if (c >= 0x4E00 && c <= 0x9FFF) {
                return String.valueOf(c);
            }
            int q = s.indexOf("question/");
            if (q >= 0 && q + 9 < s.length()) {
                return String.valueOf(s.charAt(q + 9));
            }
            return String.valueOf(Character.toUpperCase(c));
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

    /**
     * tab 头：左侧蓝色胶囊里放页面标题首字，右侧画 ×，整体一个组件自绘，
     * 避免子组件在 tab 里被压成 0 尺寸而看不到任何东西。
     */
    static final class TabHeader extends JComponent {

        private static final int CHIP = 13;
        private static final int W = 30;
        private static final int H = 16;
        private static final Color ACCENT = new Color(0x0B6BCB);

        private String ch;
        private final Runnable onClose;

        TabHeader(String ch, String tooltip, Runnable onClose) {
            this.ch = ch;
            this.onClose = onClose;
            setToolTipText(tooltip);
            setPreferredSize(new Dimension(W, H));
            setMinimumSize(new Dimension(W, H));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    if (e.getX() >= CHIP + 2) {
                        onClose.run();
                    }
                }
            });
        }

        void setTitle(String title) {
            String t = title == null ? "" : title.trim();
            setToolTipText(t);
            ch = t.isEmpty() ? ch : t.substring(0, 1);
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            int h = getHeight();
            int chipY = Math.max(0, (h - CHIP) / 2);
            g2.setColor(ACCENT);
            g2.fillRoundRect(1, chipY, CHIP, CHIP, CHIP, CHIP);

            String s = ch == null || ch.isEmpty() ? "知" : ch;
            g2.setColor(Color.WHITE);
            g2.setFont(getFont().deriveFont(Font.BOLD, 9f));
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(s, 1 + (CHIP - fm.stringWidth(s)) / 2,
                    chipY + (CHIP + fm.getAscent() - fm.getDescent()) / 2);

            g2.setColor(JBColor.GRAY);
            g2.setFont(getFont().deriveFont(Font.PLAIN, 11f));
            FontMetrics fm2 = g2.getFontMetrics();
            String x = "×";
            int xx = CHIP + 2 + (getWidth() - CHIP - 2 - fm2.stringWidth(x)) / 2;
            g2.drawString(x, xx, (h + fm2.getAscent() - fm2.getDescent()) / 2);
            g2.dispose();
        }
    }
}
