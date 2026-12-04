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
        System.out.println("PosStockCheckTest: 10 checks passed");
    }

    private static PosStockCheck.StockReply reply(String message) {
        return PosStockCheck.StockReply.parse(message);
    }

    private static void check(boolean matches, String scenario) {
        if (!matches) throw new AssertionError(scenario);
    }
}
