package com.posassist;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dialog;
import java.awt.Font;
import java.awt.KeyEventDispatcher;
import java.awt.KeyboardFocusManager;
import java.awt.Window;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.KeyListener;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Vector;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JLayeredPane;
import javax.swing.JPanel;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import javax.swing.table.TableModel;

final class PosStockCheck {
    private static final String SHARED = "com.ipt.epbfrw.EpbSharedObjects";
    private static final String POS_GLOBAL = "com.ipt.app.posn.util.EpbPosGlobal";
    private static final String SCAN_LISTENER = "com.ipt.app.posn.ui.POSN$5";
    private static final String CENTER = "com.epb.framework.NotificationCenter";
    private static final String CENTER_LISTENER = CENTER + "Listener";
    private static final String DEFAULT_MODE = "shilin";
    private static final int TIMEOUT_MS = 5000;
    private static final Color WARNING = new Color(166, 35, 32);

    // EPB supplies addNotificationCenterListener only. Register once, and drop the POS reference on close.
    private static boolean listenerInstalled;
    private static volatile PosStockCheck active;

    private final Object posn;
    private final JTextField input;
    private final JTable lines;
    private final KeyListener nativeKey;
    private final String mode;
    private final KeyboardFocusManager keyboard = KeyboardFocusManager.getCurrentKeyboardFocusManager();
    private final KeyEventDispatcher gate = this::intercept;
    private final KeyListener scanKey = new KeyAdapter() {
        public void keyPressed(KeyEvent event) { scan(event); }
        public void keyReleased(KeyEvent event) { nativeKey.keyReleased(event); }
        public void keyTyped(KeyEvent event) { nativeKey.keyTyped(event); }
    };
    private final Map<String, String> warehouseNames = new HashMap<>();
    private final Timer timeout = new Timer(TIMEOUT_MS, event -> showWarning(false));
    private boolean processing;
    private boolean closed;
    private Ticket pending;
    private JLabel checking;
    private JDialog dialog;

    static PosStockCheck attach(Object posn, String field, JTable lines) {
        String mode = Home.value("config/posassist.properties", "enablePosStockCheck", DEFAULT_MODE);
        if ("false".equalsIgnoreCase(mode) || lines == null) return null;
        Object component = Safe.field(posn, field);
        if (!(component instanceof JTextField)) return null;
        JTextField input = (JTextField) component;
        KeyListener[] listeners = input.getKeyListeners();
        // EPB's scanner calls the first listener directly. Preserve its exact position.
        if (listeners.length == 0 || !SCAN_LISTENER.equals(listeners[0].getClass().getName())) {
            PosLog.warn("零庫存提醒：POS 條碼事件版本不符，保留原生刷碼");
            return null;
        }
        if (!installNotificationListener()) return null;
        PosStockCheck check = new PosStockCheck(posn, input, lines, listeners[0], mode);
        replaceListener(input, listeners[0], check.scanKey);
        check.keyboard.addKeyEventDispatcher(check.gate);
        active = check;
        return check;
    }

    private PosStockCheck(Object posn, JTextField input, JTable lines, KeyListener nativeKey, String mode) {
        this.posn = posn;
        this.input = input;
        this.lines = lines;
        this.nativeKey = nativeKey;
        this.mode = mode;
        timeout.setRepeats(false);
    }

    private static void replaceListener(JTextField field, KeyListener from, KeyListener to) {
        KeyListener[] listeners = field.getKeyListeners();
        for (KeyListener listener : listeners) field.removeKeyListener(listener);
        for (KeyListener listener : listeners) field.addKeyListener(listener == from ? to : listener);
    }

    private static synchronized boolean installNotificationListener() {
        if (listenerInstalled) return true;
        try {
            Class<?> api = Class.forName(CENTER_LISTENER);
            Class<?> centerType = Class.forName(CENTER);
            Object center = centerType.getMethod("getInstance").invoke(null);
            Object listener = Safe.proxy(CENTER_LISTENER, (proxy, method, args) -> {
                if ("notificationPushed".equals(method.getName()) && args != null && args.length == 1
                    && args[0] instanceof Object[]) {
                    PosStockCheck check = active;
                    Thread source = Thread.currentThread();
                    Object[] notices = (Object[]) args[0];
                    if (check != null && source.getClass().getName().endsWith("$LineInformationRetrieverThread")) {
                        SwingUtilities.invokeLater(() -> Safe.guard("讀取 POS 原生庫存回覆",
                            () -> check.notification(source, notices)));
                    }
                }
                return null;
            });
            if (listener == null) return false;
            centerType.getMethod("addNotificationCenterListener", api).invoke(center, listener);
            listenerInstalled = true;
        } catch (ReflectiveOperationException | LinkageError failure) {
            PosLog.warn("零庫存提醒：無法接收 EPB 原生通知", failure);
        }
        return listenerInstalled;
    }

    private boolean enabled() {
        if ("true".equalsIgnoreCase(mode)) return true;
        if (!DEFAULT_MODE.equalsIgnoreCase(mode)) return false;
        return "004".equals(Safe.text(Safe.field(posn, "shopIdTextField")))
            && "01".equals(sharedText("getOrgId"));
    }

    boolean isBusy() {
        return processing || pending != null;
    }

    boolean submitReorder(KeyListener listener, KeyEvent event) {
        if (listener != scanKey) return false;
        if (!isBusy()) nativeKey.keyPressed(event);
        else event.consume();
        return true;
    }

    private boolean intercept(KeyEvent event) {
        if (!isBusy()) return false;
        if (dialog != null && event.getKeyCode() == KeyEvent.VK_ENTER
            && SwingUtilities.isDescendingFrom(event.getComponent(), dialog)) return true;
        if (pending == null || event.getComponent() != input || event.getKeyCode() == KeyEvent.VK_TAB) return false;
        event.consume();
        return true;
    }

    private void scan(KeyEvent event) {
        if (event.isConsumed()) return;
        if (event.getKeyCode() != KeyEvent.VK_ENTER) {
            nativeKey.keyPressed(event);
            return;
        }
        if (!isBusy() && (closed || !enabled())) {
            nativeKey.keyPressed(event);
            return;
        }
        if (!SwingUtilities.isEventDispatchThread()) {
            String barcode = input.getText();
            event.consume();
            SwingUtilities.invokeLater(() -> {
                if (!closed && !isBusy()) {
                    input.setText(barcode);
                    scan(new KeyEvent(input, KeyEvent.KEY_PRESSED, event.getWhen(), event.getModifiersEx(),
                        KeyEvent.VK_ENTER, '\n'));
                }
            });
            return;
        }
        if (isBusy()) {
            if (pending != null) input.setText("");
            event.consume();
            return;
        }
        if (input.getText().trim().isEmpty()) {
            nativeKey.keyPressed(event);
            return;
        }

        List<Line> before = snapshot(lines.getModel());
        Object previousRequest = wizardRequest();
        processing = true;
        try {
            nativeKey.keyPressed(event);
            if (closed) return;
            Line item = added(before, snapshot(lines.getModel()), currentPlu());
            if (item == null) return; // Invalid code, a cancelled native dialog or a non-stock item.
            Object request = wizardRequest();
            begin(item, request == previousRequest ? null : request);
        } finally {
            processing = false;
        }
    }

    private static String currentPlu() {
        try {
            Object logic = Class.forName(POS_GLOBAL).getField("epbPoslogic").get(null);
            return clean(Safe.field(Safe.field(logic, "epbPosPlu"), "pluId"));
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            return "";
        }
    }

    private static Object wizardRequest() {
        Object wizard = Safe.staticCall(SHARED, "getWizard", new Class<?>[0], new Object[0]);
        Object module = Safe.declaredField(wizard, "documentRelatedInformationRetrieverModule");
        return Safe.declaredField(module, "lineInformationRetrieverThread");
    }

    private static String sharedText(String method) {
        return clean(Safe.staticCall(SHARED, method, new Class<?>[0], new Object[0]));
    }

    private void begin(Line item, Object request) {
        Object detail = Safe.declaredField(request, "detailEntityInstance");
        String requestStock = clean(Safe.call(detail, "getStkId"));
        String warehouse = clean(Safe.call(detail, "getStoreId"));
        Thread source = request instanceof Thread && item.stock.equalsIgnoreCase(requestStock)
            ? (Thread) request : null;
        Ticket ticket = new Ticket(item, source, sharedText("getOrgId"), warehouse);
        pending = ticket;
        showChecking();
        if (source == null || warehouse.isEmpty()) {
            SwingUtilities.invokeLater(() -> {
                if (pending == ticket) showWarning(false);
            });
        } else {
            timeout.restart();
        }
    }

    private void notification(Thread source, Object[] notices) {
        Ticket ticket = pending;
        if (ticket == null || dialog != null || ticket.source != source) return;
        for (Object notice : notices) {
            StockReply reply = StockReply.parse(clean(Safe.call(notice, "getMessage")));
            if (reply == null || !ticket.item.stock.equalsIgnoreCase(reply.stock)) continue;
            if (reply.warehouse.equalsIgnoreCase(ticket.warehouse)) {
                complete(ticket, reply.quantity);
                return;
            }
            String cacheKey = ticket.org + "/" + ticket.warehouse;
            String expected = warehouseNames.get(cacheKey);
            if (expected != null) {
                if (reply.warehouse.equalsIgnoreCase(expected)) complete(ticket, reply.quantity);
                continue;
            }
            lookupWarehouse(ticket, reply, cacheKey);
            return;
        }
    }

    private void lookupWarehouse(Ticket ticket, StockReply reply, String cacheKey) {
        if (ticket.org.isEmpty() || ticket.lookupStarted) return;
        ticket.lookupStarted = true;
        new SwingWorker<String, Void>() {
            protected String doInBackground() {
                // Lookup the label for the ID already chosen by POSN. Inventory still comes from Wizard.
                List<Vector> rows = VipQuery.run("SELECT NAME FROM STOREMAS WHERE ORG_ID = ? AND STORE_ID = ?",
                    Arrays.<Object>asList(ticket.org, ticket.warehouse), 2).rows;
                return rows != null && rows.size() == 1 && !rows.get(0).isEmpty() ? clean(rows.get(0).get(0)) : "";
            }

            protected void done() {
                Safe.guard("比對 POS 倉別名稱", () -> {
                    String name;
                    try {
                        name = get();
                    } catch (Exception failure) {
                        return;
                    }
                    if (closed || name.isEmpty()) return;
                    warehouseNames.put(cacheKey, name);
                    if (reply.warehouse.equalsIgnoreCase(name)) complete(ticket, reply.quantity);
                });
            }
        }.execute();
    }

    private void complete(Ticket ticket, BigDecimal quantity) {
        if (pending != ticket || dialog != null) return;
        if (quantity.signum() == 0) showWarning(true);
        else finish();
    }

    private void showChecking() {
        if (input.getRootPane() == null) return;
        JLayeredPane pane = input.getRootPane().getLayeredPane();
        checking = new JLabel("正在查詢本店庫存", SwingConstants.CENTER);
        checking.setOpaque(true);
        checking.setBackground(new Color(255, 244, 210));
        checking.setForeground(new Color(88, 57, 12));
        checking.setBorder(BorderFactory.createEmptyBorder(5, 12, 5, 12));
        int width = checking.getPreferredSize().width;
        checking.setBounds(Math.max(0, (pane.getWidth() - width) / 2), 4,
            width, checking.getPreferredSize().height);
        pane.add(checking, JLayeredPane.PALETTE_LAYER);
        pane.repaint();
    }

    private void hideChecking() {
        if (checking == null) return;
        Component parent = checking.getParent();
        if (parent instanceof JLayeredPane) {
            ((JLayeredPane) parent).remove(checking);
            parent.repaint();
        }
        checking = null;
    }

    private void showWarning(boolean zero) {
        if (pending == null || dialog != null) return;
        boolean itemPresent = snapshot(lines.getModel()).stream().anyMatch(line ->
            line.key().equals(pending.item.key()) && line.quantity.compareTo(pending.item.quantity) == 0);
        if (!itemPresent) {
            finish();
            return;
        }
        timeout.stop();
        hideChecking();
        Window owner = SwingUtilities.getWindowAncestor(input);
        if (owner == null || !input.isShowing()) {
            finish();
            return;
        }
        String title = zero ? "本店庫存 0" : "庫存未確認";
        PosLog.info("POS 庫存提醒：" + title + "，存貨 " + pending.item.stock + "，倉別 " + pending.warehouse);
        dialog = new JDialog(owner, title, Dialog.ModalityType.DOCUMENT_MODAL);
        dialog.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        JPanel content = new JPanel(new BorderLayout(12, 14));
        content.setBorder(BorderFactory.createEmptyBorder(20, 24, 20, 24));
        JLabel heading = new JLabel(title);
        heading.setForeground(zero ? WARNING : new Color(130, 83, 0));
        heading.setFont(heading.getFont().deriveFont(Font.BOLD, 23f));
        content.add(heading, BorderLayout.NORTH);
        JPanel details = new JPanel(new java.awt.GridLayout(0, 1, 0, 5));
        details.add(new JLabel(pending.item.name));
        details.add(new JLabel("存貨代碼 " + pending.item.stock));
        details.add(new JLabel(zero ? "請核對實物與庫存。" : "請自行核對本店庫存。"));
        content.add(details, BorderLayout.CENTER);
        JButton confirm = new JButton(zero ? "確認" : "確認繼續");
        confirm.addActionListener(event -> finish());
        JPanel actions = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 0, 0));
        actions.add(confirm);
        content.add(actions, BorderLayout.SOUTH);
        dialog.setContentPane(content);
        dialog.pack();
        dialog.setLocationRelativeTo(input);
        dialog.setVisible(true);
    }

    private void finish() {
        timeout.stop();
        hideChecking();
        pending = null;
        if (dialog != null) {
            JDialog closing = dialog;
            dialog = null;
            closing.dispose();
        }
        if (!closed && input.isShowing()) {
            input.setText("");
            SwingUtilities.invokeLater(input::requestFocusInWindow);
        }
    }

    void close() {
        closed = true;
        if (active == this) active = null;
        keyboard.removeKeyEventDispatcher(gate);
        replaceListener(input, scanKey, nativeKey);
        finish();
    }

    static List<Line> snapshot(TableModel model) {
        List<Line> result = new ArrayList<>();
        if (model == null) return result;
        int id = PosnHook.columnOf(model, "ID");
        int stock = PosnHook.columnOf(model, "STOCK_ID");
        int qty = PosnHook.columnOf(model, "STK_QTY");
        int name = PosnHook.columnOf(model, "DESCRIPTION");
        int plu = PosnHook.columnOf(model, "PLU");
        if (id < 0 || stock < 0 || qty < 0) return result;
        for (int row = 0; row < model.getRowCount(); row++) {
            String code = clean(model.getValueAt(row, stock));
            BigDecimal quantity = number(clean(model.getValueAt(row, qty)));
            if (!code.isEmpty() && quantity != null) {
                result.add(new Line(clean(model.getValueAt(row, id)), code, quantity,
                    name < 0 ? "" : clean(model.getValueAt(row, name)), plu < 0 ? "" : clean(model.getValueAt(row, plu))));
            }
        }
        return result;
    }

    static Line added(List<Line> before, List<Line> after, String plu) {
        Map<String, BigDecimal> previous = new HashMap<>();
        for (Line line : before) previous.put(line.key(), line.quantity.abs());
        Map<String, Line> changed = new HashMap<>();
        Map<String, Line> matching = new HashMap<>();
        for (Line line : after) {
            BigDecimal old = previous.getOrDefault(line.key(), BigDecimal.ZERO);
            if (line.quantity.abs().compareTo(old) <= 0) continue;
            changed.put(line.stock, line);
            if (!plu.isEmpty() && plu.equalsIgnoreCase(line.plu)) matching.put(line.stock, line);
        }
        if (matching.size() == 1) return matching.values().iterator().next();
        return changed.size() == 1 ? changed.values().iterator().next() : null;
    }

    private static String clean(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private static BigDecimal number(String text) {
        if (!text.matches("[-+]?(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\\.[0-9]+)?")) return null;
        return new BigDecimal(text.replace(",", ""));
    }

    static final class Line {
        final String id, stock, name, plu;
        final BigDecimal quantity;

        Line(String id, String stock, BigDecimal quantity, String name, String plu) {
            this.id = id;
            this.stock = stock;
            this.quantity = quantity;
            this.name = name;
            this.plu = plu;
        }

        String key() { return id + "/" + stock; }
    }

    static final class StockReply {
        final String stock, warehouse;
        final BigDecimal quantity;

        private StockReply(String stock, String warehouse, BigDecimal quantity) {
            this.stock = stock;
            this.warehouse = warehouse;
            this.quantity = quantity;
        }

        static StockReply parse(String message) {
            Map<String, String> values = new HashMap<>();
            for (String line : message.split("\\r?\\n")) {
                int tab = line.indexOf('\t');
                if (tab < 0) continue;
                String label = line.substring(0, tab).trim();
                if (!"項次".equals(label) && !"倉庫".equals(label) && !"庫存量".equals(label)) continue;
                if (values.put(label, line.substring(tab + 1).trim()) != null) return null;
            }
            String item = clean(values.get("項次"));
            String store = clean(values.get("倉庫"));
            BigDecimal qty = number(clean(values.get("庫存量")));
            return item.isEmpty() || store.isEmpty() || qty == null ? null : new StockReply(item, store, qty);
        }
    }

    private static final class Ticket {
        final Line item;
        final Thread source;
        final String org, warehouse;
        boolean lookupStarted;

        Ticket(Line item, Thread source, String org, String warehouse) {
            this.item = item;
            this.source = source;
            this.org = org;
            this.warehouse = warehouse;
        }
    }
}
