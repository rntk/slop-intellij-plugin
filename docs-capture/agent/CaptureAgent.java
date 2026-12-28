import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.accessibility.Accessible;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleExtendedText;
import javax.accessibility.AccessibleText;
import javax.swing.AbstractButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JTable;
import javax.swing.JTree;
import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;
import java.awt.Component;
import java.awt.Container;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Window;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Reports what is on the IDE's screen, so the capture scripts can find controls by name instead of by pixel position.
 * It only reads component properties: clicks and keys come from xdotool, as a user's would. Listens on the loopback
 * interface only. Load it with -javaagent:capture-agent.jar=PORT.
 */
public final class CaptureAgent {
    private static final int MAX_ROWS = 400;
    private static final int MAX_TEXT = 200;

    private CaptureAgent() {
    }

    public static void premain(String port, Instrumentation instrumentation) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), Integer.parseInt(port)), 0);
        server.createContext("/components", exchange -> reply(exchange, snapshot(CaptureAgent::visit)));
        // The places on screen where editors and text fields show the text given as the query.
        server.createContext("/text", exchange -> {
            String text = URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8);
            reply(exchange, snapshot((component, window, out) -> visitText(component, window, text, out)));
        });
        server.start();
    }

    private interface Visitor {
        void visit(Component component, String window, StringBuilder out);
    }

    private static void reply(HttpExchange exchange, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, body.length);
        try (var out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static String snapshot(Visitor visitor) {
        AtomicReference<String> result = new AtomicReference<>("[]");
        try {
            SwingUtilities.invokeAndWait(() -> {
                StringBuilder out = new StringBuilder("[");
                for (Window window : Window.getWindows()) {
                    if (window.isShowing()) visitor.visit(window, windowTitle(window), out);
                }
                result.set(out.append("]").toString());
            });
        } catch (Exception problem) {
            problem.printStackTrace();
        }
        return result.get();
    }

    private static String windowTitle(Window window) {
        if (window instanceof java.awt.Frame frame) return frame.getTitle();
        if (window instanceof java.awt.Dialog dialog) return dialog.getTitle();
        return "";
    }

    private static void visit(Component component, String window, StringBuilder out) {
        if (!component.isShowing()) return;
        Point origin = component.getLocationOnScreen();
        Rectangle visible = component instanceof JComponent swing
            ? swing.getVisibleRect()
            : new Rectangle(component.getSize());
        if (!visible.isEmpty()) {
            visible.translate(origin.x, origin.y);
            append(out, window, component.getClass().getName(), component.getName(), accessibleName(component), text(component),
                component instanceof JComponent swing ? swing.getToolTipText() : null, visible, component.isEnabled(),
                component.isFocusOwner());
            appendRows(component, window, origin, out);
        }
        if (component instanceof Container container) {
            for (Component child : container.getComponents()) visit(child, window, out);
        }
    }

    private static void visitText(Component component, String window, String text, StringBuilder out) {
        if (!component.isShowing()) return;
        AccessibleContext context = component instanceof Accessible accessible ? accessible.getAccessibleContext() : null;
        AccessibleText content = context == null ? null : context.getAccessibleText();
        if (content instanceof AccessibleExtendedText extended && component instanceof JComponent swing) {
            String all = extended.getTextRange(0, content.getCharCount());
            Point origin = component.getLocationOnScreen();
            for (int at = all == null ? -1 : all.indexOf(text); at >= 0; at = all.indexOf(text, at + 1)) {
                Rectangle bounds = content.getCharacterBounds(at);
                Rectangle last = content.getCharacterBounds(at + text.length() - 1);
                if (bounds != null && last != null) {
                    appendRow(out, window, component.getClass().getName(), text, bounds.union(last), swing.getVisibleRect(), origin);
                }
            }
        }
        if (component instanceof Container container) {
            for (Component child : container.getComponents()) visitText(child, window, text, out);
        }
    }

    /** Rows of trees, lists and tables are painted, not components, so they are listed separately. */
    private static void appendRows(Component component, String window, Point origin, StringBuilder out) {
        if (component instanceof JTree tree) {
            for (int row = 0; row < Math.min(tree.getRowCount(), MAX_ROWS); row++) {
                String label = String.valueOf(tree.getPathForRow(row).getLastPathComponent());
                appendRow(out, window, "tree-row", label, tree.getRowBounds(row), tree.getVisibleRect(), origin);
            }
        } else if (component instanceof JList<?> list) {
            for (int row = 0; row < Math.min(list.getModel().getSize(), MAX_ROWS); row++) {
                String label = String.valueOf(list.getModel().getElementAt(row));
                appendRow(out, window, "list-row", label, list.getCellBounds(row, row), list.getVisibleRect(), origin);
            }
        } else if (component instanceof JTable table) {
            for (int row = 0; row < Math.min(table.getRowCount(), MAX_ROWS); row++) {
                for (int column = 0; column < table.getColumnCount(); column++) {
                    String label = String.valueOf(table.getValueAt(row, column));
                    appendRow(out, window, "table-cell", label, table.getCellRect(row, column, false), table.getVisibleRect(), origin);
                }
            }
        }
    }

    private static void appendRow(
        StringBuilder out, String window, String type, String label, Rectangle bounds, Rectangle visible, Point origin
    ) {
        if (bounds == null) return;
        Rectangle shown = bounds.intersection(visible);
        if (shown.isEmpty()) return;
        shown.translate(origin.x, origin.y);
        append(out, window, type, null, null, label, null, shown, true, false);
    }

    private static String accessibleName(Component component) {
        try {
            AccessibleContext context = component instanceof Accessible accessible ? accessible.getAccessibleContext() : null;
            return context == null ? null : context.getAccessibleName();
        } catch (RuntimeException problem) {
            return null;
        }
    }

    private static String text(Component component) {
        if (component instanceof AbstractButton button) return button.getText();
        if (component instanceof JLabel label) return label.getText();
        if (component instanceof JTextComponent field) return field.getText();
        return null;
    }

    private static void append(
        StringBuilder out, String window, String type, String name, String accessible, String text, String tooltip,
        Rectangle bounds, boolean enabled, boolean focused
    ) {
        if (out.length() > 1) out.append(",\n");
        out.append("{\"window\":").append(quote(window))
            .append(",\"class\":").append(quote(type))
            .append(",\"name\":").append(quote(name))
            .append(",\"accessible\":").append(quote(accessible))
            .append(",\"text\":").append(quote(text))
            .append(",\"tooltip\":").append(quote(tooltip))
            .append(",\"bounds\":[").append(bounds.x).append(',').append(bounds.y).append(',')
            .append(bounds.width).append(',').append(bounds.height).append(']')
            .append(",\"enabled\":").append(enabled)
            .append(",\"focused\":").append(focused).append('}');
    }

    private static String quote(String value) {
        if (value == null) return "null";
        StringBuilder out = new StringBuilder("\"");
        value.codePoints().limit(MAX_TEXT).forEach(point -> {
            if (point == '"' || point == '\\') out.append('\\').appendCodePoint(point);
            else if (point < 0x20) out.append(' ');
            else out.appendCodePoint(point);
        });
        return out.append('"').toString();
    }
}
