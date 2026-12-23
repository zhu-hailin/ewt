import com.sun.jna.Native;
import dev.ewt.terminal.SessionKind;
import dev.ewt.terminal.TerminalSession;
import dev.ewt.terminal.win32.Win32;
import javax.swing.*;
import java.awt.*;
import java.awt.event.InputEvent;

/**
 * 独立 Windows 桌面回归测试。会移动鼠标、点击测试窗并打开两个临时会话，不发送按键。
 * 在空目录用 JBR 25 运行 java -ea -cp "插件解压目录/lib/*;IDEA目录/lib/*" FocusCheck.java
 * 测试期间请勿移动鼠标。测试只校验 Win32 焦点，不校验 IME 上屏。
 */
class FocusCheck {
    static final Win32 win = Win32.INSTANCE;
    static final Canvas host = new Canvas();
    static final JTextArea editor = new JTextArea("EWT focus test");
    static JFrame frame;
    static Robot robot;
    static int checks;

    static long window(TerminalSession session) throws Exception {
        var field = TerminalSession.class.getDeclaredField("windowHwnd");
        field.setAccessible(true);
        return field.getLong(session);
    }

    static void click(Component component, TerminalSession target) throws Exception {
        var origin = component.getLocationOnScreen();
        int y = component == host ? component.getHeight() * 3 / 4 : component.getHeight() / 2;
        robot.mouseMove(origin.x + component.getWidth() / 2, origin.y + y);
        Thread.sleep(65);
        long root = Native.getComponentID(frame);
        long hit = win.windowAtPointer();
        if (win.rootAncestor(hit) == null || win.rootAncestor(hit) != root ||
                (target == null ? hit != root : !win.isDescendantOf(hit, window(target)))) {
            throw new AssertionError("Test window obscured or wrong terminal visible");
        }
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        try {
            Thread.sleep(80);
        } finally {
            robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
        }
        Thread.sleep(130);
        long expected = target == null ? root : win.findInputSite(window(target));
        long actual = win.foregroundFocus();
        if (actual != expected) {
            throw new AssertionError("Expected HWND " + expected + ", got " + actual);
        }
        checks++;
    }

    static void start(TerminalSession session) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            session.setHost(Native.getComponentID(host));
            session.activate(true);
        });
        for (int i = 0; i < 100 && !session.isAliveForInput(); i++) Thread.sleep(100);
        if (!session.isAliveForInput()) throw new AssertionError("Terminal startup timed out");
        Thread.sleep(400);
    }

    static void roundTrips(TerminalSession session, int count) throws Exception {
        for (int i = 0; i < count; i++) {
            click(host, session);
            click(editor, null);
        }
    }

    static TerminalSession create(SessionKind kind) {
        return new TerminalSession(kind, System.getProperty("user.dir"), error -> {
            throw new AssertionError(error);
        });
    }

    public static void main(String[] args) throws Exception {
        robot = new Robot();
        var point = MouseInfo.getPointerInfo().getLocation();
        var shell = create(SessionKind.POWERSHELL);
        var agent = create(SessionKind.OPENCODE);
        try {
            SwingUtilities.invokeAndWait(() -> {
                frame = new JFrame("EWT isolated focus check");
                frame.setLayout(new GridLayout(1, 2));
                frame.add(editor);
                frame.add(host);
                frame.setSize(920, 440);
                frame.setLocationRelativeTo(null);
                frame.setAlwaysOnTop(true);
                frame.setVisible(true);
                editor.requestFocusInWindow();
            });
            Thread.sleep(500);
            click(editor, null);
            start(shell);
            roundTrips(shell, 1);
            SwingUtilities.invokeAndWait(shell::deactivate);
            start(agent);
            Thread.sleep(3200);
            roundTrips(agent, 3);
            SwingUtilities.invokeAndWait(() -> { agent.deactivate(); shell.activate(true); });
            Thread.sleep(300);
            roundTrips(shell, 3);
            SwingUtilities.invokeAndWait(() -> { shell.deactivate(); agent.activate(true); });
            Thread.sleep(300);
            roundTrips(agent, 1);
            System.out.println("Passed " + checks + " native focus checks");
        } finally {
            shell.close();
            agent.close();
            Thread.sleep(700);
            if (frame != null) SwingUtilities.invokeAndWait(frame::dispose);
            robot.mouseMove(point.x, point.y);
        }
    }
}
