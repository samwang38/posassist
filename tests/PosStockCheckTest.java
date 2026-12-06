package com.posassist;

import java.math.BigDecimal;
import javax.swing.table.DefaultTableModel;

public final class PosStockCheckTest {
    public static void main(String[] args) {
        PosStockCheck.StockReply zero = reply("倉庫\t士林倉\n項次\t00012345\n庫存量\t0.00");
        check(zero != null && zero.quantity.signum() == 0, "explicit zero");
        check(zero.stock.equals("00012345") && zero.warehouse.equals("士林倉"), "exact identifiers");
        PosStockCheck.StockReply positive = reply("倉庫\t士林EC備貨倉\r\n項次\t00012345\r\n庫存量\t1,200");
        check(positive != null && positive.quantity.compareTo(new BigDecimal("1200")) == 0, "grouped quantity");
        check(!positive.warehouse.equals(zero.warehouse), "warehouses remain distinct");
        check(reply("倉庫\t\n項次\t00012345\n庫存量\t0") == null, "blank warehouse is unknown");
        check(reply("倉庫\t士林倉\n項次\t00012345\n庫存量\t-") == null, "placeholder is unknown");
        check(reply("倉庫\t士林倉\n項次\t00012345\n庫存量\t0\n庫存量\t1") == null, "duplicate label is ambiguous");
        PosStockCheck.StockReply shortage = reply("倉庫\t士林倉\n項次\t50400105\n庫存量不足！");
        check(shortage != null && shortage.shortage && shortage.quantity == null, "native shortage without a number");
        PosStockCheck.StockReply shortageValue = reply("倉庫\t士林倉\r\n項次\t50400105\r\n庫存量\t不足!");
        check(shortageValue != null && shortageValue.shortage, "shortage as the quantity label's value");
        check(reply("倉庫\t\n項次\t50400105\n庫存量不足！") == null, "shortage without a warehouse is unknown");
        check(reply("倉庫\t士林倉\n項次\t50400105\n備註\t庫存量不足！") == null, "free-text remark is not inventory");
        String iphone = "倉庫\t士林倉\n項次\t07313588\n";
        PosStockCheck.StockReply related = reply(iphone + "庫存量\t19關聯存貨\n26500392\n代收保費- AppleCare+");
        check(related != null && related.stock.equals("07313588") && related.quantity.intValueExact() == 19,
            "native iPhone inventory followed by AppleCare");
        PosStockCheck.StockReply relatedZero = reply(iphone + "庫存量\t0\n關聯存貨\t26500392\n庫存量\t12");
        check(relatedZero != null && relatedZero.quantity.signum() == 0, "related inventory cannot override main zero");
        PosStockCheck.StockReply relatedShortage = reply(iphone + "庫存量不足！關聯存貨\n26500392");
        check(relatedShortage != null && relatedShortage.shortage, "shortage before inline related section");
        check(reply(iphone + "關聯存貨\t26500392\n庫存量\t19") == null, "related quantity is not the main quantity");
        check(reply(iphone + "庫存量\t19不明文字") == null, "unknown suffix remains unknown");

        String[] columns = {"ID", "PLU", "STOCK_ID", "STK_QTY", "DESCRIPTION"};
        DefaultTableModel cart = new DefaultTableModel(columns, 0);
        cart.addRow(new Object[] {1, "A", "00012345", BigDecimal.ONE, "主機"});
        java.util.List<PosStockCheck.Line> before = PosStockCheck.snapshot(cart);
        check(PosStockCheck.added(before, PosStockCheck.snapshot(cart), "A") == null, "unchanged cart");
        cart.setValueAt(new BigDecimal("2"), 0, 3);
        PosStockCheck.Line repeated = PosStockCheck.added(before, PosStockCheck.snapshot(cart), "A");
        check(repeated != null && repeated.stock.equals("00012345"), "same SKU quantity increases");
        cart.addRow(new Object[] {2, "B", "00012346", "1", "配件"});
        PosStockCheck.Line selected = PosStockCheck.added(before, PosStockCheck.snapshot(cart), "B");
        check(selected != null && selected.stock.equals("00012346"), "match current PLU when two lines change");
        check(PosStockCheck.isUnmanaged(line("99900948"), "P", "99900948", "N"), "non-stock service");
        check(PosStockCheck.isUnmanaged(line("99200234"), "P", "99200234", "N"), "non-stock promotion");
        check(PosStockCheck.isUnmanaged(line("11111111"), "P", "11111111", "N"), "another non-stock PLU");
        check(PosStockCheck.isUnmanaged(line("22222222"), "P", "", "N"), "verified PLU if native stock ID is absent");
        check(!PosStockCheck.isUnmanaged(line("99900949"), "P", "99900949", "S"), "fixed prefix is not an exemption");
        check(!PosStockCheck.isUnmanaged(line("50400105"), "P", "99200234", "N"), "previous item's type must not carry over");
        check(PosStockCheck.isUnmanaged(line("888"), "P", "888", "S"), "stock code 888 bypasses even when marked managed");
        check(PosStockCheck.isUnmanaged(line("888"), "", "", ""), "stock code 888 bypasses without PLU metadata");
        check(!PosStockCheck.isUnmanaged(line("8880"), "888", "8880", "S"), "PLU 888 does not exempt a different stock code");
        System.out.println("PosStockCheckTest: 28 checks passed");
    }

    private static PosStockCheck.Line line(String stock) {
        return new PosStockCheck.Line("1", stock, BigDecimal.ONE, "商品", "P");
    }

    private static PosStockCheck.StockReply reply(String message) {
        return PosStockCheck.StockReply.parse(message);
    }

    private static void check(boolean matches, String scenario) {
        if (!matches) throw new AssertionError(scenario);
    }
}
