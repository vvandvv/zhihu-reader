package com.github.newnovicechen.zhihureader.toolWindow;

import com.intellij.ide.BrowserUtil;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.JBColor;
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
import java.util.ArrayList;
import java.util.List;

/**
 * 知乎侧边栏：上方是内容流，点开内容在下方分屏里以新 tab 打开，关闭 tab 回到纯列表。
 * 登录态、接口签名、评论与回复都由网页自身处理，插件不直连任何知乎接口。
 */
public final class ZhihuToolWindowFactory implements ToolWindowFactory {

    private static final String BASE = "https://www.zhihu.com";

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

        private final JBCefBrowser list = new JBCefBrowser(BASE + "/follow");
        private final JTabbedPane tabs = new JTabbedPane(JTabbedPane.TOP);
        private final JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT);
        private final JPanel root = new JPanel(new BorderLayout());
        private final List<JBCefBrowser> browsers = new ArrayList<>();
        private final List<JBCefJSQuery> queries = new ArrayList<>();

        ZhihuPanel() {
            browsers.add(list);

            split.setTopComponent(list.getComponent());
            split.setBottomComponent(tabs);
            split.setResizeWeight(1.0);
            split.setContinuousLayout(false);
            split.setBorder(null);
            split.setDividerSize(0);
            tabs.setVisible(false);

            root.add(buildBar(), BorderLayout.NORTH);
            root.add(split, BorderLayout.CENTER);

            hook(list);
        }

        JComponent getRoot() {
            return root;
        }

        private JComponent buildBar() {
            JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 3));
            bar.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border()));

            bar.add(button("←", () -> {
                CefBrowser c = list.getCefBrowser();
                if (c != null && c.canGoBack()) {
                    c.goBack();
                }
            }));
            bar.add(button("→", () -> {
                CefBrowser c = list.getCefBrowser();
                if (c != null && c.canGoForward()) {
                    c.goForward();
                }
            }));
            bar.add(button("关注", () -> list.loadURL(BASE + "/follow")));
            bar.add(button("推荐", () -> list.loadURL(BASE + "/")));
            bar.add(button("热榜", () -> list.loadURL(BASE + "/hot")));
            bar.add(button("收藏", () -> list.loadURL(BASE + "/collections")));
            bar.add(button("消息", () -> list.loadURL(BASE + "/notifications")));
            bar.add(button("刷新", () -> {
                CefBrowser c = list.getCefBrowser();
                if (c != null) {
                    c.reload();
                }
            }));
            bar.add(button("浏览器", () -> {
                CefBrowser c = list.getCefBrowser();
                if (c != null) {
                    BrowserUtil.browse(c.getURL());
                }
            }));
            return bar;
        }

        private static JButton button(String text, Runnable action) {
            JButton b = new JButton(text);
            b.setFocusable(false);
            b.setMargin(new Insets(2, 8, 2, 8));
            b.setFont(b.getFont().deriveFont(Font.PLAIN, 12f));
            b.addActionListener(e -> action.run());
            return b;
        }

        /** 拦截站内内容链接，转到下方分屏；页面每次加载完都重新注入 */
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
                public void onLoadEnd(CefBrowser cb, CefFrame frame, int httpStatusCode) {
                    cb.executeJavaScript(js, cb.getURL(), 0);
                }
            }, cef);

            browser.getJBCefClient().addDisplayHandler(new CefDisplayHandlerAdapter() {
                @Override
                public void onTitleChange(CefBrowser cb, String title) {
                    SwingUtilities.invokeLater(() -> updateTitle(cb, title));
                }
            }, cef);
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
                tabs.addTab(dp.shortTitle(), dp);
                tabs.setTabComponentAt(tabs.getTabCount() - 1, dp.getHeader());
                tabs.setSelectedComponent(dp);
                hook(dp.browser);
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

    /** 下方分屏里的一个详情 tab */
    static final class DetailPane extends JPanel {

        final String url;
        final JBCefBrowser browser;
        private final JLabel label = new JLabel();
        private final JPanel header = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));

        DetailPane(ZhihuPanel owner, String url) {
            super(new BorderLayout());
            this.url = url;
            this.browser = new JBCefBrowser(url);

            label.setText(shortTitle());
            header.setOpaque(false);
            header.add(label);

            JButton close = new JButton("×");
            close.setFocusable(false);
            close.setBorderPainted(false);
            close.setContentAreaFilled(false);
            close.setMargin(new Insets(0, 2, 0, 0));
            close.setToolTipText("关闭");
            close.addActionListener(e -> owner.closeTab(this));
            header.add(close);

            add(browser.getComponent(), BorderLayout.CENTER);
        }

        JComponent getHeader() {
            return header;
        }

        String shortTitle() {
            String s = url.replaceFirst("^https?://", "");
            return s.length() > 30 ? s.substring(0, 30) + "…" : s;
        }

        void setTitle(String title) {
            String t = title == null ? "" : title.trim();
            if (t.isEmpty()) {
                t = shortTitle();
            } else if (t.length() > 24) {
                t = t.substring(0, 24) + "…";
            }
            label.setText(t);
            label.setToolTipText(url);
        }
    }
}
