package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;

import java.nio.charset.Charset;
import java.util.*;

abstract class AbstractAsm {

    protected static final int MAX_CONV_PASSES = 32;
    protected static final int BYTES_PER_LST_LINE = 8;

    protected final Charset cs;
    protected final List<AsmLexer.SourceLine> program;
    protected final Map<String, Integer> symTable = new TreeMap<>();
    protected final NavigableMap<Integer, Integer> memBytes = new TreeMap<>();
    protected final List<int[]> dsZones = new ArrayList<>();
    protected final Set<String> equNames = new LinkedHashSet<>();
    protected final List<String> lstLines = new ArrayList<>();
    protected final Set<String> diagList = new LinkedHashSet<>();

    protected boolean unresolvedRef;
    protected int minOrigin = -1;
    protected int overwriteCount;
    protected int curAddr;
    protected boolean strictMode;
    protected boolean emitMode;

    protected AbstractAsm(final @NotNull Charset cs, final @NotNull List<AsmLexer.SourceLine> program) {
        this.cs = cs;
        this.program = program;
    }

    protected abstract void emitInstruction(@NotNull AsmLexer.SourceLine line);

    @NotNull
    protected final AsmResult compile() {
        String prevSnap = symTable.toString();
        for (int pass = 0; pass < MAX_CONV_PASSES; pass++) {
            diagList.clear();
            executePass(false, false);
            final String snap = symTable.toString();
            if (prevSnap.equals(snap)) {
                break;
            }
            prevSnap = snap;
        }
        if (!prevSnap.equals(symTable.toString())) {
            final String names = equNames.isEmpty() ? "(EQU нет)" : String.join(", ", equNames);
            diagList.add("зависимости EQU/DS не сходятся за " + MAX_CONV_PASSES + " проходов; проверьте цикл EQU: " + names);
        }

        executePass(true, false);
        executePass(true, true);

        final byte[] blob = packBinary();
        return new AsmResult(
                blob,
                (blob.length == 0) ? 0 : minOrigin,
                new TreeMap<>(symTable),
                new ArrayList<>(lstLines),
                new ArrayList<>(diagList),
                overwriteCount);
    }
    private void executePass(final boolean strict, final boolean emit) {
        curAddr = 0;
        minOrigin = -1;
        strictMode = strict;
        emitMode = emit;
        memBytes.clear();
        dsZones.clear();
        equNames.clear();
        overwriteCount = 0;
        if (emit) {
            lstLines.clear();
        }
        for (final AsmLexer.SourceLine line : program) {
            try {
                if (processLine(line)) {
                    break;
                }
            } catch (final AsmError err) {
                diagList.add(err.getMessage());
            }
        }
    }

    private boolean processLine(final @NotNull AsmLexer.SourceLine line) {
        if (line.syntaxError != null) {
            throw line.syntaxError;
        }
        final String op = line.upperInstruction();
        if (line.labelName != null) {
            if ("EQU".equals(op)) {
                processEqu(line.labelName, line);
                appendListing(-1, line);
                return false;
            }
            registerSymbol(line.labelName, curAddr, line.lineNumber);
        }
        if (op.isEmpty()) {
            appendListing(-1, line);
            return false;
        }
        return switch (op) {
            case "END" -> {
                appendListing(-1, line);
                yield true;
            }
            case "ORG" -> {
                checkOperandCount(line, 1);
                curAddr = evalAddress(line.operands.getFirst(), line.lineNumber);
                appendListing(curAddr, line);
                yield false;
            }
            case "EQU" -> throw new AsmError(line.lineNumber, "EQU требует ИМЯ: и значение");
            case "DS", "DEFS" -> {
                processDs(line);
                yield false;
            }
            case "DB", "DEFB" -> {
                processDb(line);
                yield false;
            }
            case "DW", "DEFW" -> {
                processDw(line);
                yield false;
            }
            default -> {
                emitInstruction(line);
                yield false;
            }
        };
    }

    private void processEqu(final @NotNull String label, final @NotNull AsmLexer.SourceLine line) {
        checkOperandCount(line, 1);
        if (strictMode && equNames.contains(label)) {
            throw new AsmError(line.lineNumber, "повторное объявление EQU " + label);
        }
        final int val = evalExpr(line.operands.getFirst(), line.lineNumber);
        if (equNames.contains(label)) {
            final Integer prev = symTable.get(label);
            if ((prev != null) && (prev != val)) {
                throw new AsmError(line.lineNumber, "EQU " + label + " не сходится: было "
                        + hex16(prev) + ", стало " + hex16(val) + " (цикл?)");
            }
        } else if (unresolvedRef && strictMode) {
            throw new AsmError(line.lineNumber, "EQU " + label + " ссылается на ещё не определённое имя (цикл?)");
        }
        registerSymbol(label, val, line.lineNumber);
        equNames.add(label);
    }
    private void processDs(final @NotNull AsmLexer.SourceLine line) {
        checkOperandCount(line, 1);
        final int size = evalNonNeg(line.operands.getFirst(), line.lineNumber, "DS");
        final int base = curAddr;
        stepAddr(curAddr, size, line.lineNumber);
        if (size > 0) {
            dsZones.add(new int[]{base, size});
            if ((minOrigin > base) || (minOrigin < 0)) {
                minOrigin = base;
            }
        }
        if (emitMode) {
            appendReserveListing(base, size, line);
        }
    }

    protected final void stepAddr(final int from, final int len, final int lineNo) {
        if ((from + len) > 0x10000) {
            throw new AsmError(lineNo, "адрес " + hex16(from + len)
                    + " выходит за 64 КБ (начало " + hex16(from) + ", байтов " + len + ")");
        }
        curAddr = from + len;
    }

    private void processDb(final @NotNull AsmLexer.SourceLine line) {
        if (line.operands.isEmpty()) {
            throw new AsmError(line.lineNumber, line.instruction + ": нет операндов");
        }
        final List<Integer> out = new ArrayList<>();
        for (final String item : line.operands) {
            if (item.isEmpty()) {
                throw new AsmError(line.lineNumber, "пустой элемент списка DB");
            }
            final char first = item.charAt(0);
            if (((first == '\'') || (first == '\"')) && isSingleQuotedString(item)) {
                for (final byte b : stripQuotes(item, line.lineNumber).getBytes(cs)) {
                    out.add(b & 0xFF);
                }
            } else {
                out.add(evalByte(item, line.lineNumber));
            }
        }
        emitBytes(line, out);
    }

    private void processDw(final @NotNull AsmLexer.SourceLine line) {
        if (line.operands.isEmpty()) {
            throw new AsmError(line.lineNumber, line.instruction + ": нет операндов");
        }
        final List<Integer> out = new ArrayList<>();
        for (final String item : line.operands) {
            if (item.isEmpty()) {
                throw new AsmError(line.lineNumber, "пустой элемент списка DW");
            }
            if ((item.charAt(0) == '\'') || (item.charAt(0) == '\"')) {
                throw new AsmError(line.lineNumber, "строка в DW");
            }
            addWord(out, evalWord(item, line.lineNumber));
        }
        emitBytes(line, out);
    }
    private static boolean isSingleQuotedString(final @NotNull String s) {
        final char q = s.charAt(0);
        int pos = 1;
        while (pos < s.length()) {
            if (s.charAt(pos) != q) {
                pos++;
            } else if ((pos + 1 < s.length()) && (s.charAt(pos + 1) == q)) {
                pos += 2;
            } else {
                return s.substring(pos + 1).trim().isEmpty();
            }
        }
        return false;
    }

    @NotNull
    private static String stripQuotes(final @NotNull String s, final int lineNo) {
        final char q = s.charAt(0);
        if ((s.length() < 2) || (s.charAt(s.length() - 1) != q)) {
            throw new AsmError(lineNo, "испорченная строка " + s);
        }
        final StringBuilder sb = new StringBuilder();
        for (int i = 1; i < s.length() - 1; i++) {
            final char c = s.charAt(i);
            sb.append(c);
            if ((c == q) && (i + 1 < s.length() - 1) && (s.charAt(i + 1) == q)) {
                i++;
            }
        }
        return sb.toString();
    }

    protected final void emitBytes(final @NotNull AsmLexer.SourceLine line, final @NotNull List<Integer> bytes) {
        final int start = curAddr;
        stepAddr(start, bytes.size(), line.lineNumber);
        if (bytes.isEmpty()) {
            return;
        }
        if ((minOrigin > start) || (minOrigin < 0)) {
            minOrigin = start;
        }
        if (emitMode) {
            int firstOver = -1;
            for (int i = 0; i < bytes.size(); i++) {
                if (memBytes.containsKey(start + i)) {
                    if (firstOver < 0) {
                        firstOver = start + i;
                    }
                    overwriteCount++;
                }
            }
            for (int i = 0; i < bytes.size(); i++) {
                memBytes.put(start + i, bytes.get(i) & 0xFF);
            }
            appendBytesListing(start, bytes, line, firstOver);
        }
    }

    protected final void appendListing(final int addr, final @NotNull AsmLexer.SourceLine line) {
        lstLines.add(formatLstRow(addr, "", line));
    }

    private void appendReserveListing(final int addr, final int len, final @NotNull AsmLexer.SourceLine line) {
        lstLines.add(formatLstRow(addr, "(рез " + hex16(len) + ')', line));
    }
    private void appendBytesListing(final int addr,
                                    final @NotNull List<Integer> bytes,
                                    final @NotNull AsmLexer.SourceLine line,
                                    final int firstOver) {
        final String note = (firstOver < 0) ? "" : (" ;!!! перезапись " + hex16(firstOver));
        final StringBuilder sb = new StringBuilder();
        for (final int b : bytes) {
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(String.format("%02X", b & 0xFF));
        }
        final String full = sb.toString();
        if (bytes.size() > BYTES_PER_LST_LINE) {
            final int cut = BYTES_PER_LST_LINE * 3 - 1;
            lstLines.add(formatLstRow(addr, full.substring(0, cut), line) + note);
            for (int off = BYTES_PER_LST_LINE; off < bytes.size(); off += BYTES_PER_LST_LINE) {
                final int end = Math.min(off + BYTES_PER_LST_LINE, bytes.size());
                final StringBuilder tail = new StringBuilder();
                for (int i = off; i < end; i++) {
                    if (!tail.isEmpty()) {
                        tail.append(' ');
                    }
                    tail.append(String.format("%02X", bytes.get(i) & 0xFF));
                }
                lstLines.add(String.format("      %-23s %5d", tail, line.lineNumber));
            }
        } else {
            lstLines.add(formatLstRow(addr, full, line) + note);
        }
    }

    @NotNull
    private static String formatLstRow(final int addr, final @NotNull String hex, final @NotNull AsmLexer.SourceLine line) {
        final String a = (addr < 0) ? "    " : String.format("%04X", addr & 0xFFFF);
        return String.format("%s  %-23s %5d  %s", a, hex, line.lineNumber, line.rawLine);
    }

    private void registerSymbol(final @NotNull String name, final int val, final int lineNo) {
        final Integer old = symTable.get(name);
        if ((old != null) && !strictMode && (old != val)) {
            symTable.put(name, val);
            return;
        }
        if ((old != null) && (old != val)) {
            throw new AsmError(lineNo, "повтор имени " + name + ": " + hex16(old) + " и " + hex16(val));
        }
        symTable.put(name, val);
    }

    protected static void addWord(final @NotNull List<Integer> bytes, final int val) {
        bytes.add(val & 0xFF);
        bytes.add((val >> 8) & 0xFF);
    }

    @NotNull
    protected static String hex16(final int val) {
        return String.format("%04Xh", val & 0xFFFF);
    }
    private byte[] packBinary() {
        if (memBytes.isEmpty() && dsZones.isEmpty()) {
            diagList.add("образ не заполнялся");
            return new byte[0];
        }
        int low = minOrigin;
        int high = memBytes.isEmpty() ? Integer.MIN_VALUE : memBytes.lastKey();
        for (final int[] zone : dsZones) {
            high = Math.max(high, zone[0] + zone[1] - 1);
        }
        if (high > 0xFFFF) {
            diagList.add("адрес " + hex16(high) + " выходит за 64 КБ (начало " + hex16(low) + ")");
            return new byte[0];
        }
        final byte[] blob = new byte[high - low + 1];
        final boolean[] reserved = new boolean[blob.length];
        for (final int[] zone : dsZones) {
            final int from = Math.max(zone[0], low);
            final int to = Math.min(zone[0] + zone[1] - 1, high);
            for (int a = from; a <= to; a++) {
                reserved[a - low] = true;
            }
        }
        final List<int[]> holes = new ArrayList<>();
        int holeStart = -1;
        for (int a = low; a <= high; a++) {
            if (!memBytes.containsKey(a) && !reserved[a - low]) {
                if (holeStart < 0) {
                    holeStart = a;
                }
            } else if (holeStart >= 0) {
                holes.add(new int[]{holeStart, a - 1});
                holeStart = -1;
            }
        }
        if (holeStart >= 0) {
            holes.add(new int[]{holeStart, high});
        }
        if (!holes.isEmpty()) {
            final StringBuilder sb = new StringBuilder("дыры:");
            for (int i = 0; i < Math.min(holes.size(), 10); i++) {
                sb.append(' ').append(hex16(holes.get(i)[0]));
                if (holes.get(i)[1] != holes.get(i)[0]) {
                    sb.append('-').append(hex16(holes.get(i)[1]));
                }
            }
            if (holes.size() > 10) {
                sb.append(" ... всего ").append(holes.size());
            }
            diagList.add(sb.toString());
        }
        for (final var e : memBytes.entrySet()) {
            blob[e.getKey() - low] = e.getValue().byteValue();
        }
        return blob;
    }

    protected final void checkOperandCount(final @NotNull AsmLexer.SourceLine line, final int expected) {
        if (line.operands.size() != expected) {
            throw new AsmError(line.lineNumber, line.instruction + ": требует " + expected
                    + " операнд(ов), есть " + line.operands.size());
        }
    }

    protected final int evalExpr(final @NotNull String expr, final int lineNo) {
        unresolvedRef = false;
        return new ExprParser(expr, lineNo, curAddr).eval();
    }

    protected final int evalByte(final @NotNull String expr, final int lineNo) {
        final int val = evalExpr(expr, lineNo);
        if ((val < -128) || (val > 255)) {
            throw new AsmError(lineNo, val + " не байт");
        }
        return val & 0xFF;
    }

    protected final int evalWord(final @NotNull String expr, final int lineNo) {
        final int val = evalExpr(expr, lineNo);
        if ((val < -32768) || (val > 0xFFFF)) {
            throw new AsmError(lineNo, val + " не слово");
        }
        return val & 0xFFFF;
    }

    protected final int evalAddress(final @NotNull String expr, final int lineNo) {
        final int val = evalExpr(expr, lineNo);
        if ((val < 0) || (val > 0xFFFF)) {
            throw new AsmError(lineNo, "адрес " + hex16(val) + " некорректен");
        }
        return val;
    }

    protected final int evalNonNeg(final @NotNull String expr, final int lineNo, final @NotNull String tag) {
        final int val = evalExpr(expr, lineNo);
        if ((val < 0) || (val > 0x10000)) {
            throw new AsmError(lineNo, tag + ": некорректный размер " + val);
        }
        return val;
    }

}
