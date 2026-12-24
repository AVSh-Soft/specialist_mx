package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import ru.avsh.specialist.mx.gui.swing.debugger.disasm.DisAsmResult;
import ru.avsh.specialist.mx.gui.swing.debugger.disasm.DisAsmZ80;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Кросс-проверка ассемблера и дизассемблера Z80 по таблицам команд проекта
 * z80-disasm Лоуренса Кестелута (https://github.com/lkesteloot/z80-disasm,
 * MIT; файлы лицензии и таблиц лежат в {@code src/test/resources/tools/z80tables/}).
 *
 * <p>Семь таблиц задают для каждого кода каноническую форму команды с
 * плейсхолдерами операндов: {@code nn} - байт, {@code nnnn} - слово,
 * {@code dd} - смещение индексного операнда, {@code offset} - относительный
 * переход. На каждую именованную строку выполняются две проверки:</p>
 * <ul>
 * <li><b>ассемблер</b>: наш текст (адаптация конвенций ниже) собирается
 * через {@link AsmZ80#assemble(String,java.nio.charset.Charset)} и обязан дать
 * каноническую кодировку - код самой строки плюс операнды нужной разрядности;</li>
 * <li><b>дизассемблер</b>: та же каноническая кодировка разбирается
 * {@link DisAsmZ80}, напечатанный текст обязан совпасть с ожидаемым.</li>
 * </ul>
 *
 * <p>Конвенции печати у нас отличаются от таблицы Кестелута осознанно
 * (см. GIGACODE.md, «Отладчик и дизассемблеры»); адаптация ожидаемого текста:</p>
 * <ul>
 * <li>АЛУ без аккумулятора: {@code SUB/AND/XOR/OR} без явного {@code A}
 * ({@code SUB A,B} таблицы -> {@code SUB B}); {@code ADD/ADC/SBC} оставляют
 * {@code A}; {@code CP} в таблице и так без {@code A};</li>
 * <li>{@code JP HL}/{@code JP IX}/{@code JP IY} печатаются со скобками
 * ({@code JP (HL)}, как у нас);</li>
 * <li>{@code RST N} печатается адресом вектора ({@code RST 08H});</li>
 * <li>недокументированные формы DDCB/FDCB с результатом в регистре печатаются
 * порядком «операнд, регистр»: {@code LD B,RLC (IX+dd)} -> {@code RLC (IX+dd),B};</li>
 * <li>числа подставляются в нашем стиле: байт - две hex-цифры ({@code 9A}),
 * слово - четыре ({@code 1234}), смещение - две ({@code 12}), цель
 * относительного перехода при нулевом смещении - {@code 0002}.</li>
 * </ul>
 *
 * <p>Зеркала недокументированных кодов ED печатаются по нашему соглашению и
 * потому заданы в тесте явно, а не берутся из таблицы (Кестелут их сворачивает
 * или оставляет пустыми): {@code NEG} для всех восьми кодов {@code 44..7C}
 * старшей тетрады, {@code RETN} для зеркал {@code 55/5D/65/6D/75/7D} (код
 * {@code 7D} есть и в таблице), {@code RETI} только для {@code 4D}; зеркала
 * {@code IM}: {@code 46/66 -> IM 0}, {@code 4E/6E -> IM 0/1},
 * {@code 56/76 -> IM 1}, {@code 5E/7E -> IM 2} - поведение снято пробником,
 * различие {@code 0} и {@code 0/1} отражает недокументированную разницу NMOS.</p>
 *
 * <p>В таблицах {@code opcodes_ddcb}/{@code opcodes_fdcb} строки зоны BIT
 * приписаны кодам на единицу выше кремния ({@code BIT 0,(IX+dd)} у них
 * на {@code 47h}, по Zilog и по живому чипу - {@code 46h}); ротации и
 * {@code RES}/{@code SET} выровнены правильно. Тест берёт код по кремнию,
 * текст оставляет табличный и проверяет совпадение сдвига assertion'ом.</p>
 *
 * <p>Направление «ассемблер» пропускает то, что наш ассемблер сознательно не
 * кодирует (решение владельца - только документированный набор Z80):
 * недокументированные {@code SLL} (CB 30..37), {@code IN F,(C)} и
 * {@code OUT (C),0} (ED 70/71), половины индексных регистров IXH/IXL/IYH/IYL,
 * недокументированные формы DDCB/FDCB с результатом в регистре; ED 63/6B тоже
 * пропущены - наш ассемблер канонизирует их в короткие {@code 22h}/{@code 2Ah}.
 * Направление «дизассемблер» проверяет всё, включая недокументированные.</p>
 *
 * @author GigaCode
 */
public final class Z80OpcodeTablesSelfTest {
    /** Каталог ресурсов с таблицами и лицензией. */
    private static final Path TABLES_DIR = Paths.get("src/test/resources/tools/z80tables");

    /** Значения операндов: слово, байт, смещение индекса; цель JR/DJNZ при смещении 0. */
    private static final int  WORD_VALUE  = 0x1234;
    private static final int  BYTE_VALUE  = 0x9A;
    private static final int  INDEX_VALUE = 0x12;
    private static final String OFFSET_TARGET = "0002";

    /** Плейсхолдеры таблиц с границами слов - подстановка чисел в ожидаемый текст. */
    private static final Pattern P_WORD   = Pattern.compile("(?<![0-9A-Za-z])nnnn(?![0-9A-Za-z])");
    private static final Pattern P_BYTE   = Pattern.compile("(?<![0-9A-Za-z])nn(?![0-9A-Za-z])");
    private static final Pattern P_INDEX  = Pattern.compile("(?<![0-9A-Za-z])dd(?![0-9A-Za-z])");
    private static final Pattern P_OFFSET = Pattern.compile("(?<![0-9A-Za-z])offset(?![0-9A-Za-z])");

    /** АЛУ, у которых в таблице явный аккумулятор, а у нас он опускается. */
    private static final Pattern P_ALU_A = Pattern.compile("^(SUB|AND|XOR|OR) A,(.+)$");
    /** Скобочная форма косвенного перехода. */
    private static final Pattern P_JUMP  = Pattern.compile("^JP (HL|IX|IY)$");
    /** Форма DDCB/FDCB с результатом в регистре: 'LD B,RLC (IX+dd)', 'LD B,RES 0,(IX+dd)'. */
    private static final Pattern P_DDCB_LD =
            Pattern.compile("^LD ([A-Z]),([A-Z][^)]*)\\((I[XY])\\+dd\\)$");
    /** То, что наш ассемблер кодирует в ddcb/fdcb: операция над (IX+dd) или бит/рез/уст. */
    private static final Pattern P_DDCB_DOC =
            Pattern.compile("^[A-Z]{2,4} \\(I[XY]\\+dd\\)$|^(BIT|RES|SET) [0-7],\\(I[XY]\\+dd\\)$");
    /** Половины индексных регистров: наш ассемблер их не кодирует. */
    private static final Pattern P_HALF_REG = Pattern.compile("I[XY][HL]");

    /** Таблицы: имя файла без расширения -> байты префикса кода. */
    private static final Map<String,int[]> TABLES = new LinkedHashMap<>();
    static {
        TABLES.put("opcodes_base", new int[0]);
        TABLES.put("opcodes_cb",   new int[]{0xCB});
        TABLES.put("opcodes_ed",   new int[]{0xED});
        TABLES.put("opcodes_dd",   new int[]{0xDD});
        TABLES.put("opcodes_fd",   new int[]{0xFD});
        TABLES.put("opcodes_ddcb", new int[]{0xDD, 0xCB});
        TABLES.put("opcodes_fdcb", new int[]{0xFD, 0xCB});
    }

    /** Зеркала ED по нашему соглашению (см. javadoc класса): код -> печатаемый текст. */
    private static final Map<Integer,String> ED_EXTRA = new LinkedHashMap<>();
    static {
        for (final int code : new int[]{0x44, 0x4C, 0x54, 0x5C, 0x64, 0x6C, 0x74, 0x7C}) {
            ED_EXTRA.put(code, "NEG");
        }
        for (final int code : new int[]{0x45, 0x55, 0x5D, 0x65, 0x6D, 0x75, 0x7D}) {
            ED_EXTRA.put(code, "RETN");
        }
        ED_EXTRA.put(0x4D, "RETI");
        ED_EXTRA.put(0x46, "IM 0");
        ED_EXTRA.put(0x66, "IM 0");
        ED_EXTRA.put(0x4E, "IM 0/1");
        ED_EXTRA.put(0x6E, "IM 0/1");
        ED_EXTRA.put(0x56, "IM 1");
        ED_EXTRA.put(0x76, "IM 1");
        ED_EXTRA.put(0x5E, "IM 2");
        ED_EXTRA.put(0x7E, "IM 2");
    }

    /** Канонические коды, в которые наш ассемблер собирает тексты зеркал ED. */
    private static final Map<String,Integer> ED_CANON = new LinkedHashMap<>();
    static {
        ED_CANON.put("NEG",  0x44);
        ED_CANON.put("RETN", 0x45);
        ED_CANON.put("RETI", 0x4D);
        ED_CANON.put("IM 0", 0x46);
        ED_CANON.put("IM 1", 0x56);
        ED_CANON.put("IM 2", 0x5E);
    }

    private static int passed;
    private static int failed;
    private static int asmSkipped;

    /**
     * Запуск проверок.
     *
     * @throws IOException если каталог ресурсов не читается
     */
    public static void main(final @NotNull String[] args) throws IOException {
        runChecks();
        System.out.println(String.format(
                "проверено: passed=%d failed=%d (направление «ассемблер» пропущено: %d)",
                passed, failed, asmSkipped));
        if (failed > 0) {
            System.exit(1);
        }
    }

    /** Прогон под JUnit: те же проверки, любая неудача даёт AssertionError. */
    @Test
    void selfChecksPass() throws IOException {
        runChecks();
        assertEquals(0, failed);
    }

    private static void runChecks() throws IOException {
        passed = 0;
        failed = 0;
        asmSkipped = 0;
        for (final Map.Entry<String,int[]> table : TABLES.entrySet()) {
            checkTable(table.getKey(), table.getValue());
        }
        check(passed > 1000, "покрытие: проверено больше тысячи форм");
    }

    /** Читает одну таблицу и прогоняет обе оси на каждой именованной строке. */
    private static void checkTable(final @NotNull String name, final int @NotNull [] prefix)
            throws IOException {
        final Path path = TABLES_DIR.resolve(name + ".dat");
        final List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        final Map<Integer,String> rows = parseRows(name, lines);
        check(rows.size() > 40, name + ": прочитано строк с текстом: " + rows.size());
        for (final Map.Entry<Integer,String> row : rows.entrySet()) {
            checkRow(name, prefix, row.getKey(), row.getValue());
        }
    }

    /** Разбор dat-файла: '0xNN текст' или '0xNN' (пустой текст); комментарии '#'. */
    private static @NotNull Map<Integer,String> parseRows(final @NotNull String name,
                                                          final @NotNull List<String> lines) {
        final Map<Integer,String> rows = new LinkedHashMap<>();
        for (final String line : lines) {
            final String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            final Matcher m = Pattern.compile("^0[xX]([0-9A-Fa-f]{2})(?:\\s+(.*))?$")
                                     .matcher(trimmed);
            check(m.matches(), name + ": формат строки таблицы: " + trimmed);
            if (!m.matches()) {
                continue;
            }
            final int code = Integer.parseInt(m.group(1), 16);
            String text = (m.group(2) == null) ? "" : m.group(2).trim();
            if (text.startsWith("shift ")) {
                continue;
            }
            if (name.equals("opcodes_ed") && ED_EXTRA.containsKey(code)) {
                text = ED_EXTRA.get(code);
            }
            if (!text.isEmpty()) {
                rows.put(code, text);
            }
        }
        return rows;
    }

    /** Обе оси одной строки таблицы. */
    private static void checkRow(final @NotNull String name, final int @NotNull [] prefix,
                                 final int code, final @NotNull String tableText) {
        // Таблицы ddcb/fdcb Кестелута приписывают тексты BIT кодам на единицу
        // выше кремния (BIT 0 у них 47h, по Zilog и по живому чипу - 46h); зоны
        // ротаций и RES/SET выровнены правильно. Код для обеих осей берём по
        // кремнию, текст оставляем табличный.
        boolean bitShift = false;
        if ((name.equals("opcodes_ddcb") || name.equals("opcodes_fdcb"))
                && tableText.startsWith("BIT ")) {
            check((code & 0x07) == 0x07,
                  name + " " + code + ": BIT-строка со сдвигом лежит на ...7");
            bitShift = true;
        }
        final int encodeCode = bitShift ? (code - 1) : code;

        final String adapted = adapt(name, tableText);
        final byte[] encoding = buildEncoding(prefix, encodeCode, adapted);
        // Зеркала ED (NEG/RETN/RETI/IM-дубликаты) наш ассемблер кодирует в
        // канонический код семейства, а не в байт зеркала: ожидание сборки
        // подменяется, ожидание печати остаётся по байту строки.
        final byte[] asmExpected = asmCanonical(name, encodeCode, adapted);

        // --- дизассемблер: канонические байты -> ожидаемый текст ---
        final int[] buf = new int[encoding.length];
        for (int i = 0; i < encoding.length; i++) {
            buf[i] = encoding[i] & 0xFF;
        }
        final DisAsmResult dis = new DisAsmZ80().disAsm(0, buf);
        final String got = normalize(dis.getText());
        final String expected = normalize(instantiate(adapted));
        if (got.equals(expected)) {
            passed++;
        } else {
            failed++;
            System.out.println(String.format(
                    "  FAIL %s %02Xh [%s]: ждали «%s», получили «%s»",
                    name, code, toHex(encoding), expected, got));
        }

        // --- ассемблер: наш текст -> канонические байты ---
        if (asmExpected == null) {
            asmSkipped++;
            return;
        }
        final AsmZ80.Result result =
                AsmZ80.assemble(instantiateForAsm(adapted), AsmZ80.KOI8_R);
        boolean ok = result.isOk();
        if (ok) {
            final byte[] image = result.getImage();
            ok = (image.length == asmExpected.length) && (result.getOrigin() == 0);
            for (int i = 0; ok && (i < image.length); i++) {
                ok = (image[i] == asmExpected[i]);
            }
        }
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println(String.format(
                    "  FAIL (asm) %s %02Xh «%s» -> [%s], ожидалось [%s]; ошибки: %s",
                    name, code, instantiateForAsm(adapted),
                    result.isOk() ? toHex(result.getImage()) : "-",
                    toHex(asmExpected), result.getErrors()));
        }
    }

    /**
     * Каноническая кодировка для направления «ассемблер»: {@code null} значит
     * «наш ассемблер эту форму сознательно не кодирует». Зеркала ED переводятся
     * в канонические коды ({@code NEG}->44h, {@code RETN}->45h, {@code RETI}->
     * 4Dh, {@code IM 0/1/2}->46h/56h/5Eh); {@code IM 0/1} - не команда, а
     * описание поведения NMOS, её пропускаем.
     */
    private static byte @NotNull [] asmCanonical(final @NotNull String name, final int code,
                                                 final @NotNull String adapted) {
        if (!assemblerEncodes(name, code, adapted)) {
            return null;
        }
        if (name.equals("opcodes_ed")) {
            final Integer canon = ED_CANON.get(adapted);
            if (canon != null) {
                return new byte[]{(byte) 0xED, canon.byteValue()};
            }
        }
        return buildEncoding(TABLES.get(name), code, adapted);
    }

    /** Адаптация текста таблицы к нашим конвенциям печати. */
    private static @NotNull String adapt(final @NotNull String name, final @NotNull String text) {
        String result = text;
        Matcher m = P_DDCB_LD.matcher(result);
        if (m.matches()) {
            final String op = m.group(2).replaceAll("[, ]+$", "");
            // RES/SET несут номер бита: 'RES 0,(IX+12),B'; ротации - без запятой
            final String separator = op.matches(".*[0-9]$") ? "," : " ";
            result = op + separator + "(" + m.group(3) + "+dd)," + m.group(1);
        }
        m = P_ALU_A.matcher(result);
        if (m.matches()) {
            result = m.group(1) + " " + m.group(2);
        }
        m = P_JUMP.matcher(result);
        if (m.matches()) {
            result = "JP (" + m.group(1) + ")";
        }
        m = Pattern.compile("^RST ([0-9A-Fa-f]+)$").matcher(result);
        if (m.matches()) {
            // в таблице номер вектора записан hex-цифрами без суффикса ('RST 10' = 0010h)
            result = String.format("RST %02XH", Integer.parseInt(m.group(1), 16));
        }
        return result;
    }

    /** Подстановка чисел вместо плейсхолдеров для ожидаемого текста дизассемблера. */
    private static @NotNull String instantiate(final @NotNull String adapted) {
        String result = P_WORD.matcher(adapted).replaceAll("1234");
        result = P_BYTE.matcher(result).replaceAll("9A");
        result = P_INDEX.matcher(result).replaceAll("12");
        result = P_OFFSET.matcher(result).replaceAll(OFFSET_TARGET);
        return result;
    }

    /**
     * Подстановка чисел для исходника ассемблера: наш диалект отличает числа
     * суффиксом, без него {@code 1234} читается десятичным, поэтому всем
     * подстановкам задаётся {@code h}, а относительному переходу - цель
     * {@code $+2} (смещение 0 от конца команды).
     */
    private static @NotNull String instantiateForAsm(final @NotNull String adapted) {
        String result = P_WORD.matcher(adapted).replaceAll("1234h");
        result = P_BYTE.matcher(result).replaceAll("9Ah");
        result = P_INDEX.matcher(result).replaceAll("12h");
        // $ в замене эскейпится: иначе '$+2' читается как ссылка на группу
        result = P_OFFSET.matcher(result).replaceAll("\\$+2");
        return result;
    }

    /** Каноническая кодировка строки: префикс, код и операнды по плейсхолдерам. */
    private static byte @NotNull [] buildEncoding(final int @NotNull [] prefix, final int code,
                                                  final @NotNull String adapted) {
        final List<Integer> out = new ArrayList<>();
        for (final int b : prefix) {
            out.add(b);
        }
        // У DDCB/FDCB смещение лежит между CB и кодом операции; второй раз
        // плейсхолдер (IX+dd)/(IY+dd) в тексте добавлять не нужно.
        final boolean indexInPrefix = (prefix.length == 2);
        if (indexInPrefix) {
            out.add(INDEX_VALUE);
        }
        out.add(code);
        for (final String token : adapted.split("[ ,]+")) {
            if (token.isEmpty()) {
                continue;
            }
            if (!indexInPrefix && P_INDEX.matcher(token).find()) {
                out.add(INDEX_VALUE);
            }
            if (P_WORD.matcher(token).find()) {
                out.add(WORD_VALUE & 0xFF);
                out.add((WORD_VALUE >> 8) & 0xFF);
            } else if (P_BYTE.matcher(token).find()) {
                out.add(BYTE_VALUE);
            } else if (P_OFFSET.matcher(token).find()) {
                out.add(0x00);
            }
        }
        final byte[] bytes = new byte[out.size()];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) out.get(i).intValue();
        }
        return bytes;
    }

    /** Кодирует ли наш ассемблер эту форму (только документированный набор Z80). */
    private static boolean assemblerEncodes(final @NotNull String name, final int code,
                                            final @NotNull String adapted) {
        if (name.equals("opcodes_cb") && (code >= 0x30) && (code <= 0x37)) {
            return false;
        }
        if ((name.equals("opcodes_ddcb") || name.equals("opcodes_fdcb"))
                && adapted.startsWith("SLL")) {
            return false;
        }
        if (name.equals("opcodes_ed") && ((code == 0x70) || (code == 0x71))) {
            return false;
        }
        if (name.equals("opcodes_ed") && adapted.equals("IM 0/1")) {
            // 'IM 0/1' - не команда; что наш парсер съедает '0/1' как выражение
            // (0/1=0 -> ED 46h) - случайность синтаксиса, не контракт.
            return false;
        }
        if (name.equals("opcodes_ed")
                && (adapted.equals("LD (nnnn),HL") || adapted.equals("LD HL,(nnnn)"))) {
            return false;
        }
        if ((name.equals("opcodes_dd") || name.equals("opcodes_fd"))
                && P_HALF_REG.matcher(adapted).find()) {
            return false;
        }
        if ((name.equals("opcodes_ddcb") || name.equals("opcodes_fdcb"))
                && !P_DDCB_DOC.matcher(adapted).matches()) {
            return false;
        }
        return true;
    }

    /** Нормализация сравнения: множество пробелов в один, верхний регистр, без хвостовых. */
    private static @NotNull String normalize(final @NotNull String text) {
        return text.replaceAll("\\s+", " ").trim().toUpperCase();
    }

    private static @NotNull String toHex(final byte @NotNull [] bytes) {
        final StringBuilder sb = new StringBuilder();
        for (final byte b : bytes) {
            sb.append(String.format("%02X ", b));
        }
        return sb.toString().trim();
    }

    private static void check(final boolean ok, final @NotNull String comment) {
        if (ok) {
            passed++;
        } else {
            failed++;
        }
        System.out.println((ok ? "  OK   " : "  FAIL ") + comment);
    }
}
