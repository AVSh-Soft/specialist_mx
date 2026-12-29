package ru.avsh.specialist.mx.units.memory.units;

import javafx.scene.input.KeyCode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Офлайн-проверка раскладки KeyboardPort: каждое утверждение сверяет строку таблицы README
 * с фактической матрицей.
 */
public final class KeyboardLayoutSelfTest {
    private static final int[] ROWS = {0x80, 0x40, 0x20, 0x10, 0x08, 0x04};
    private static final int[] COLS = {0x800, 0x400, 0x200, 0x100, 0x80, 0x40, 0x20, 0x10, 0x08, 0x04, 0x02, 0x01};

    private static int fPassed;
    private static int fFailed;

    /**
     * Создаёт порт в режиме монитора: порт A - вывод, порт B - ввод, C3-C0 - вывод (PR = 0x92).
     */
    private static KeyboardPort freshPort(final boolean st) {
        final KeyboardPort port = new KeyboardPort(null);
        port.setKeyboardMode(st);
        port.writeByte(3, 0x92);
        return port;
    }

    /**
     * Маска клетки по её записи вида "B7C3" или "B3A0".
     */
    private static int cell(final String position) {
        final int row = 7 - (position.charAt(1) - '0');
        final int column = position.charAt(3) - '0';
        final int col = position.charAt(2) == 'A' ? 4 + (7 - column) : 3 - column;
        return (ROWS[row] << 12) | COLS[col];
    }

    /**
     * Проверяет, что нажатие клавиши закрывает все перечисленные клетки по их строкам.
     * <p>
     * Клетки, где маска включает бит виртуального Shift (SHIFT_FORCE_ON/OFF), порт отдаёт
     * нулём по строке при любом столбце: сброс бита PB1 неотличим от клетки строки B2,
     * поэтому такие клетки проверяются только по строке, и в списке их несколько.
     */
    private static void expect(final String title,
                               final boolean st,
                               final KeyCode key,
                               final String text,
                               final boolean shift,
                               final String... positions) {

        final KeyboardPort port = freshPort(st);
        port.keyCodeReceiver(shift, KeyCode.SHIFT, "");
        port.keyCodeReceiver(true, key, text);
        final StringBuilder got = new StringBuilder();
        for (final String position : positions) {
            final int expected = cell(position);
            final int row = expected >> 12;
            final int col = expected & 0xFFF;
            port.writeByte(0, 0xFF & ~(col & 0xFF));
            port.writeByte(2, 0xFF & ~(col >> 8));
            port.writeByte(1, 0xFF & ~row);
            if ((port.readByte(1) & row) == 0) {
                got.append(position).append(' ');
            } else {
                got.append('-');
            }
        }
        final String actual = got.toString().trim();
        final String expected = String.join(" ", positions);
        if (actual.equals(expected)) {
            fPassed++;
            System.out.printf("ok   %-46s %s%n", title, actual);
        } else {
            fFailed++;
            System.out.printf("FAIL %-46s %s (ожидалось %s)%n", title, actual, expected);
        }
    }

    /**
     * Проверяет, что виртуальный Shift не сдвигает клетку: нажатие клавиши не закрывает
     * клетку из списка (это клетки строк, которые в текущей раскладке клавиша не занимает).
     */
    private static void expectFree(final String title,
                                   final boolean st,
                                   final KeyCode key,
                                   final String text,
                                   final boolean shift,
                                   final String... positions) {

        final KeyboardPort port = freshPort(st);
        port.keyCodeReceiver(shift, KeyCode.SHIFT, "");
        port.keyCodeReceiver(true, key, text);
        for (final String position : positions) {
            final int expected = cell(position);
            final int row = expected >> 12;
            final int col = expected & 0xFFF;
            port.writeByte(0, 0xFF & ~(col & 0xFF));
            port.writeByte(2, 0xFF & ~(col >> 8));
            port.writeByte(1, 0xFF & ~row);
            if ((port.readByte(1) & row) == 0) {
                fFailed++;
                System.out.printf("FAIL %-46s %s нажата, а должна быть свободна%n", title, position);
                return;
            }
        }
        fPassed++;
        System.out.printf("ok   %-46s свободны: %s%n", title, String.join(" ", positions));
    }

    private static void checkClearBuffer() {
        final KeyboardPort cleared = freshPort(false);
        cleared.keyCodeReceiver(true, KeyCode.A, "");
        cleared.clearKeyBuffer();
        final int row = ROWS[3];
        final int col = COLS[3];
        cleared.writeByte(0, 0xFF & ~(col & 0xFF));
        cleared.writeByte(2, 0xFF & ~(col >> 8));
        cleared.writeByte(1, 0xFF & ~row);
        if ((cleared.readByte(1) & row) != 0) {
            fPassed++;
            System.out.println("ok   clearKeyBuffer очищает буфер клавиш");
        } else {
            fFailed++;
            System.out.println("FAIL clearKeyBuffer очищает буфер клавиш");
        }
    }

    /**
     * Вся последовательность проверок раскладок: общая для main() и прогона под JUnit.
     */
    private static void runChecks() {
        // Раскладка "Специалист MX"
        expect("MX B2C3: Alt - Р/Л",                 false, KeyCode.ALT        , "", false, "B2C3");
        expect("MX B2C2: Home",                      false, KeyCode.HOME       , "", false, "B2C2");
        expect("MX B2C1: Up",                        false, KeyCode.UP         , "", false, "B2C1");
        expect("MX B2C0: Down",                      false, KeyCode.DOWN       , "", false, "B2C0");
        expect("MX B2A7: F11 - ПВ",                  false, KeyCode.F11        , "", false, "B2A7");
        expect("MX B2A6: F12 - АР2",                 false, KeyCode.F12        , "", false, "B2A6");
        expect("MX B2A3: Tab - ПВ",                  false, KeyCode.TAB        , "", false, "B2A3");
        expect("MX B7C3: Esc - ESC",                 false, KeyCode.ESCAPE     , "", false, "B7C3");
        expect("MX B7C2: F10 - КОИ",                 false, KeyCode.F10        , "", false, "B7C2");
        expect("MX B7A0: Del - СТР",                 false, KeyCode.DELETE     , "", false, "B7A0");
        expect("MX B6C2: 1",                         false, KeyCode.DIGIT1     , "", false, "B6C2");
        expect("MX B6C1: 2 и Shift+2 (кавычка)",     false, KeyCode.DIGIT2     , "", false, "B6C1");
        expect("MX B6C0: 3",                         false, KeyCode.DIGIT3     , "", false, "B6C0");
        expect("MX B5C2: C",                         false, KeyCode.C          , "", false, "B5C2");
        expect("MX B5C1: U",                         false, KeyCode.U          , "", false, "B5C1");
        expect("MX B5C0: K",                         false, KeyCode.K          , "", false, "B5C0");
        expect("MX B4C2: Y",                         false, KeyCode.Y          , "", false, "B4C2");
        expect("MX B4C1: W",                         false, KeyCode.W          , "", false, "B4C1");
        expect("MX B4C0: A",                         false, KeyCode.A          , "", false, "B4C0");
        expect("MX B3C1: S",                         false, KeyCode.S          , "", false, "B3C1");
        expect("MX B3C0: M",                         false, KeyCode.M          , "", false, "B3C0");
        expect("MX B3C3: Q",                         false, KeyCode.Q          , "", false, "B3C3");
        expect("MX B3A0: Bksp",                      false, KeyCode.BACK_SPACE , "", false, "B3A0");
        expect("MX рус к (R) - K",                   false, KeyCode.R          , "к", false, "B5C0");
        expectFree("MX ; - не занята (@ только с Shift)", false, KeyCode.SEMICOLON, "", false, "B3A2");
        expectFree("MX Shift+; - клетка B2 не занята", false, KeyCode.SEMICOLON, "", true ,
                "B2C3", "B2C2", "B2C1", "B2C0", "B2A7", "B2A6", "B2A5", "B2A4", "B2A3", "B2A2", "B2A1", "B2A0");

        // Раскладка стандартного "Специалиста"
        expect("ST B7C3: F1",                        true , KeyCode.F1         , "", false, "B7C3");
        expect("ST B7C2: F2",                        true , KeyCode.F2         , "", false, "B7C2");
        expect("ST B7C0: F4",                        true , KeyCode.F4         , "", false, "B7C0");
        expect("ST B7A2: F10 - Ч.Ф",                 true , KeyCode.F10        , "", false, "B7A2");
        expect("ST B7A1: F11 - Б.Ф",                 true , KeyCode.F11        , "", false, "B7A1");
        expect("ST B7A0: Del - СТР",                 true , KeyCode.DELETE     , "", false, "B7A0");
        expect("ST B2A7: Tab - TAB",                 true , KeyCode.TAB        , "", false, "B2A7");
        expect("ST B2A6: Esc - АР2",                 true , KeyCode.ESCAPE     , "", false, "B2A6");
        expect("ST B2A3: F12 - ПВ",                  true , KeyCode.F12        , "", false, "B2A3");
        expect("ST B2C2: Home",                      true , KeyCode.HOME       , "", false, "B2C2");
        expect("ST B2C1: Up",                        true , KeyCode.UP         , "", false, "B2C1");
        expect("ST B2C0: Down",                      true , KeyCode.DOWN       , "", false, "B2C0");

        checkClearBuffer();

    }

    /**
     * Точка входа: протокол приёмки в консоль и код возврата для запуска вручную.
     */
    static void main(final String[] args) {
        runChecks();
        System.out.printf("%npassed=%d failed=%d%n", fPassed, fFailed);
        if (fFailed != 0) {
            System.exit(1);
        }
    }

    /**
     * Прогон под JUnit: те же проверки, любая неудача даёт AssertionError.
     */
    @Test
    void selfChecksPass() {
        runChecks();
        assertEquals(0, fFailed);
    }
}
