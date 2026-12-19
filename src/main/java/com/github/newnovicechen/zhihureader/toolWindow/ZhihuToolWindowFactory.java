package com.github.newnovicechen.zhihureader.toolWindow;

import com.intellij.ide.BrowserUtil;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.JBColor;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import com.intellij.ui.jcef.JBCefApp;
import com.intellij.ui.jcef.JBCefBrowser;
import org.cef.browser.CefBrowser;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.awt.*;

/**
 * 知乎侧边栏：用 JCEF 内嵌知乎网页。
 * 登录态、接口签名、评论与回复都由网页自身处理，不依赖任何私有接口。
 */
public final class ZhihuToolWindowFactory implements ToolWindowFactory {

    private static final String BASE = "https://www.zhihu.com";

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        Content content;
        if (JBCefApp.isSupported()) {
            JBCefBrowser browser = new JBCefBrowser(BASE + "/follow");
            content = ContentFactory.getInstance().createContent(withBar(browser), "", false);
            content.setDisposer(browser);
        } else {
            content = ContentFactory.getInstance().createContent(unsupported(), "", false);
        }
        toolWindow.getContentManager().addContent(content);
    }

    private static JComponent withBar(JBCefBrowser browser) {
        JPanel root = new JPanel(new BorderLayout());
        root.add(buildBar(browser), BorderLayout.NORTH);
        root.add(browser.getComponent(), BorderLayout.CENTER);
        return root;
    }

    private static JComponent buildBar(JBCefBrowser browser) {
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 3));
        bar.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border()));

        bar.add(button("←", () -> {
            CefBrowser c = browser.getCefBrowser();
            if (c != null && c.canGoBack()) {
                c.goBack();
            }
        }));
        bar.add(button("→", () -> {
            CefBrowser c = browser.getCefBrowser();
            if (c != null && c.canGoForward()) {
                c.goForward();
            }
        }));
        bar.add(button("关注", () -> browser.loadURL(BASE + "/follow")));
        bar.add(button("推荐", () -> browser.loadURL(BASE + "/")));
        bar.add(button("热榜", () -> browser.loadURL(BASE + "/hot")));
        bar.add(button("收藏", () -> browser.loadURL(BASE + "/collections")));
        bar.add(button("消息", () -> browser.loadURL(BASE + "/notifications")));
        bar.add(button("刷新", () -> {
            CefBrowser c = browser.getCefBrowser();
            if (c != null) {
                c.reload();
            }
        }));
        bar.add(button("浏览器", () -> {
            CefBrowser c = browser.getCefBrowser();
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

    private static JComponent unsupported() {
        JPanel p = new JPanel(new BorderLayout());
        p.add(new JLabel("<html><body style='padding:14px'>"
                + "当前 IDE 没有可用的 JCEF 内核，无法内嵌知乎页面。<br><br>"
                + "请使用 IDE 自带的 JetBrains Runtime 启动。"
                + "</body></html>"), BorderLayout.NORTH);
        return p;
    }
}
