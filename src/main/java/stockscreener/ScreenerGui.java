package stockscreener;

import javax.swing.*;
import javax.swing.table.DefaultTableModel;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;

/** Minimal Swing front end for the stock screener. */
public class ScreenerGui extends JFrame {

    private final JPasswordField bqKey = new JPasswordField(envOrEmpty("BUSINESSQUANT_API_KEY"), 24);
    private final JPasswordField avKey = new JPasswordField(envOrEmpty("ALPHAVANTAGE_API_KEY"), 24);

    private final JTextField peMin = new JTextField("13", 6), peMax = new JTextField("25", 6);
    private final JTextField capMin = new JTextField("10", 6), capMax = new JTextField("20", 6);
    private final JTextField sector = new JTextField(10);
    private final JTextField manualTickers = new JTextField(24);

    private final JSpinner years = new JSpinner(new SpinnerNumberModel(5, 2, 20, 1));
    private final JTextField roicMin = new JTextField("35", 6), roicMax = new JTextField("90", 6);
    private final JComboBox<Object> plan = new JComboBox<>();
    private final JTextField perMinute = new JTextField("5", 5), perDay = new JTextField("25", 5);
    private final JSpinner usedToday = new JSpinner(new SpinnerNumberModel(0, 0, 1_000_000, 1));
    private static final String CUSTOM = "Custom...";
    private final JSpinner maxSymbols = new JSpinner(new SpinnerNumberModel(10, 1, 10000, 1));

    private final DefaultTableModel metricModel = new DefaultTableModel(
            new Object[]{"Metric", "Years of growth", "Red flag limit", "Red flag size", "Make-up"}, 0);
    private final JTable metricTable = new JTable(metricModel);

    private final JTextArea log = new JTextArea();
    private final JLabel status = new JLabel("Ready");
    private final JButton run = new JButton("Run screen");
    private final JButton stop = new JButton("Stop");

    private SwingWorker<Void, String> worker;

    public ScreenerGui() {
        super("Stock Screener");
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
            // fall back to the default look and feel
        }
        setDefaultCloseOperation(EXIT_ON_CLOSE);

        RateLimit.PRESETS.forEach(plan::addItem);
        plan.addItem(CUSTOM);
        plan.addActionListener(e -> applyPlan());
        applyPlan();

        // defaults, same as the original Interface.java
        addMetric("returnOnCapitalEmployed", "4", "", "3", "1");
        addMetric("freeCashFlowYield", "4", "", "3", "1");
        addMetric("eps", "4", "", "3", "0");
        addMetric("revenue", "4", "", "3", "1");

        JComboBox<String> metricNames = new JComboBox<>(
                new String[]{"returnOnCapitalEmployed", "freeCashFlowYield", "eps", "revenue", "netIncome"});
        metricNames.setEditable(true);
        metricTable.getColumnModel().getColumn(0).setCellEditor(new DefaultCellEditor(metricNames));
        metricTable.setPreferredScrollableViewportSize(new Dimension(520, 90));

        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        top.setBorder(BorderFactory.createEmptyBorder(8, 8, 4, 8));
        top.add(section("API keys", row("BusinessQuant", bqKey, "Alpha Vantage", avKey)));
        top.add(section("1. Pre-filter (BusinessQuant) - leave a box empty to skip it",
                row("P/E min", peMin, "max", peMax, "Market cap ($B) min", capMin, "max", capMax, "Sector", sector),
                row("Or screen these tickers only (comma-separated, skips the pre-filter)", manualTickers)));
        top.add(section("2. Screen (Alpha Vantage)",
                row("Plan", plan, "Calls/min", perMinute, "Calls/day (empty = no cap)", perDay,
                        "Used today", usedToday),
                row("Years of data", years, "ROIC min (%)", roicMin, "max (%)", roicMax,
                        "Max symbols to screen", maxSymbols),
                metricsPanel()));

        log.setEditable(false);
        log.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));

        stop.setEnabled(false);
        run.addActionListener(e -> start());
        stop.addActionListener(e -> {
            if (worker != null) {
                worker.cancel(true);
            }
        });
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.LEFT));
        bottom.add(run);
        bottom.add(stop);
        bottom.add(status);

        JPanel north = new JPanel(new BorderLayout());
        north.add(top, BorderLayout.CENTER);
        north.add(bottom, BorderLayout.SOUTH);

        setLayout(new BorderLayout());
        add(north, BorderLayout.NORTH);
        add(new JScrollPane(log), BorderLayout.CENTER);
        setSize(860, 780);
        setLocationRelativeTo(null);
    }

    // ------------------------------------------------------------------ run

    private void start() {
        if (metricTable.isEditing()) {
            metricTable.getCellEditor().stopCellEditing();
        }
        final Config cfg;
        try {
            cfg = readConfig();
        } catch (IllegalArgumentException ex) {
            JOptionPane.showMessageDialog(this, ex.getMessage(), "Check your inputs", JOptionPane.WARNING_MESSAGE);
            return;
        }

        log.setText("");
        run.setEnabled(false);
        stop.setEnabled(true);
        worker = new SwingWorker<>() {
            @Override
            protected Void doInBackground() {
                runScreen(cfg, this::publish);
                return null;
            }

            @Override
            protected void process(List<String> lines) {
                lines.forEach(l -> log.append(l + "\n"));
                log.setCaretPosition(log.getDocument().getLength());
            }

            @Override
            protected void done() {
                run.setEnabled(true);
                stop.setEnabled(false);
                if (isCancelled()) {
                    log.append("Stopped.\n");
                    status.setText("Stopped");
                    return;
                }
                try {
                    get();
                    status.setText("Done");
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    log.append("ERROR: " + cause.getMessage() + "\n");
                    status.setText("Failed");
                }
            }
        };
        worker.execute();
    }

    /** Runs on the background thread. */
    private void runScreen(Config cfg, java.util.function.Consumer<String> out) {
        List<String> symbols;
        if (!cfg.tickers.isEmpty()) {
            symbols = cfg.tickers;
        } else {
            out.accept("Fetching tickers from BusinessQuant...");
            symbols = cfg.bq.getTickers();
            out.accept("Pre-filter matched " + symbols.size() + " tickers.");
        }
        if (symbols.size() > cfg.maxSymbols) {
            out.accept("Screening the first " + cfg.maxSymbols + " (raise 'Max symbols' for more).");
            symbols = symbols.subList(0, cfg.maxSymbols);
        }

        out.accept(cfg.planSummary);
        List<String> passed = new ArrayList<>();
        int n = 0;
        for (String symbol : symbols) {
            if (worker.isCancelled()) {
                return;
            }
            Integer left = cfg.screener.callsRemainingToday();
            if (left != null && left < cfg.screener.maxCallsPerSymbol()) {
                out.accept("Stopping: " + left + " calls left today, and a symbol can need up to "
                        + cfg.screener.maxCallsPerSymbol() + ".");
                out.accept("Not screened: " + symbols.subList(n, symbols.size()));
                break;
            }
            n++;
            final String label = "Screening " + symbol + " (" + n + "/" + symbols.size() + ")";
            SwingUtilities.invokeLater(() -> status.setText(label));
            try {
                String result = cfg.screener.fullScreening(symbol);
                if (Screener.FAILED.equals(result)) {
                    out.accept("  fail  " + symbol);
                } else {
                    out.accept("  PASS  " + symbol);
                    passed.add(symbol);
                }
            } catch (Screener.ApiLimitException ex) {
                out.accept("API limit reached: " + ex.getMessage());
                out.accept("Not screened: " + symbols.subList(n - 1, symbols.size()));
                break;
            } catch (RuntimeException ex) {
                if (worker.isCancelled()) {
                    return;
                }
                out.accept("  skip  " + symbol + " - " + ex.getMessage());
            }
        }
        out.accept("");
        out.accept("Passed (" + passed.size() + "): " + String.join(", ", passed));
    }

    // --------------------------------------------------------------- config

    private static class Config {
        BusinessQuantClient bq;
        Screener screener;
        List<String> tickers = new ArrayList<>();
        int maxSymbols;
        String planSummary;
    }

    private Config readConfig() {
        Config c = new Config();

        String av = new String(avKey.getPassword()).trim();
        if (av.isEmpty()) {
            throw new IllegalArgumentException("Enter your Alpha Vantage API key.");
        }

        for (String t : manualTickers.getText().split("[,\\s]+")) {
            if (!t.isBlank()) {
                c.tickers.add(t.trim().toUpperCase());
            }
        }
        if (c.tickers.isEmpty()) {
            Double capMinB = dbl(capMin, "Market cap min"), capMaxB = dbl(capMax, "Market cap max");
            c.bq = new BusinessQuantClient(new String(bqKey.getPassword()).trim(),
                    dbl(peMax, "P/E max"), dbl(peMin, "P/E min"),
                    capMinB == null ? null : Math.round(capMinB * 1e9),
                    capMaxB == null ? null : Math.round(capMaxB * 1e9),
                    sector.getText());
            if (!c.bq.hasConditions()) {
                throw new IllegalArgumentException("Set at least one pre-filter, or enter tickers to screen.");
            }
            if (new String(bqKey.getPassword()).isBlank()) {
                throw new IllegalArgumentException("Enter your BusinessQuant API key, or enter tickers instead.");
            }
        }

        int yearsTotal = (Integer) years.getValue();
        Double rMin = dbl(roicMin, "ROIC min"), rMax = dbl(roicMax, "ROIC max");
        if (rMin != null && rMax != null && rMin > rMax) {
            throw new IllegalArgumentException("ROIC min is larger than ROIC max.");
        }

        List<Object[]> params = new ArrayList<>();
        for (int r = 0; r < metricModel.getRowCount(); r++) {
            String name = cell(r, 0);
            if (name == null) {
                continue;
            }
            Object[] row = new Object[5];
            row[0] = name;
            for (int col = 1; col <= 4; col++) {
                row[col] = intCell(r, col, name);
            }
            if (row[1] != null && (Integer) row[1] > yearsTotal) {
                throw new IllegalArgumentException(name + ": years of growth (" + row[1]
                        + ") cannot be larger than years of data (" + yearsTotal + ").");
            }
            params.add(row);
        }

        RateLimit rate = readPlan();
        int used = (Integer) usedToday.getValue();
        c.screener = new Screener(av, rate, used, yearsTotal,
                rMax == null ? null : rMax / 100.0, rMin == null ? null : rMin / 100.0, params);
        c.planSummary = "Plan: " + rate.perMinute + " calls/min (one call every "
                + String.format("%.1f", rate.minIntervalMs() / 1000.0) + "s), "
                + (rate.perDay == null ? "no daily cap" : rate.perDay + "/day, " + used + " already used")
                + ". A symbol can use up to " + c.screener.maxCallsPerSymbol() + " calls.";
        c.maxSymbols = (Integer) maxSymbols.getValue();
        return c;
    }

    /** Presets fill in and lock the limit boxes; Custom unlocks them. */
    private void applyPlan() {
        Object sel = plan.getSelectedItem();
        boolean custom = !(sel instanceof RateLimit);
        if (!custom) {
            RateLimit r = (RateLimit) sel;
            perMinute.setText(String.valueOf(r.perMinute));
            perDay.setText(r.perDay == null ? "" : String.valueOf(r.perDay));
        }
        perMinute.setEditable(custom);
        perDay.setEditable(custom);
    }

    private RateLimit readPlan() {
        try {
            int perMin = Integer.parseInt(perMinute.getText().trim());
            String d = perDay.getText().trim();
            return new RateLimit("plan", perMin, d.isEmpty() ? null : Integer.valueOf(d));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Calls/min and calls/day must be whole numbers (calls/day may be empty).");
        }
    }

    private static Double dbl(JTextField f, String name) {
        String s = f.getText().trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a number.");
        }
    }

    private String cell(int row, int col) {
        Object v = metricModel.getValueAt(row, col);
        String s = v == null ? "" : v.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private Integer intCell(int row, int col, String metric) {
        String s = cell(row, col);
        if (s == null) {
            return null;
        }
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(metric + ": '" + s + "' in column '"
                    + metricModel.getColumnName(col) + "' must be a whole number (or empty).");
        }
    }

    // -------------------------------------------------------------- widgets

    private JPanel metricsPanel() {
        JButton add = new JButton("Add metric");
        add.addActionListener(e -> addMetric("netIncome", "", "", "", ""));
        JButton remove = new JButton("Remove selected");
        remove.addActionListener(e -> {
            if (metricTable.isEditing()) {
                metricTable.getCellEditor().cancelCellEditing();
            }
            int[] rows = metricTable.getSelectedRows();
            for (int i = rows.length - 1; i >= 0; i--) {
                metricModel.removeRow(rows[i]);
            }
        });
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        buttons.add(add);
        buttons.add(remove);
        buttons.add(new JLabel("Empty cell = check off. Make-up 0 = off."));

        JPanel p = new JPanel(new BorderLayout());
        p.add(new JScrollPane(metricTable), BorderLayout.CENTER);
        p.add(buttons, BorderLayout.SOUTH);
        return p;
    }

    private void addMetric(String name, String yog, String rfl, String rfs, String mu) {
        metricModel.addRow(new Object[]{name, yog, rfl, rfs, mu});
    }

    private static JPanel section(String title, JComponent... rows) {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBorder(BorderFactory.createTitledBorder(title));
        for (JComponent r : rows) {
            r.setAlignmentX(Component.LEFT_ALIGNMENT);
            p.add(r);
        }
        return p;
    }

    /** A row of alternating labels and components. */
    private static JPanel row(Object... items) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        for (Object item : items) {
            p.add(item instanceof String ? new JLabel((String) item) : (Component) item);
        }
        return p;
    }

    private static String envOrEmpty(String name) {
        String v = System.getenv(name);
        return v == null ? "" : v;
    }
}
