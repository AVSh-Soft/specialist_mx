package ru.avsh.specialist.mx.tools;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Самопроверка сборщика загрузочного образа CP/M {@link CpmImageBuilder}.
 *
 * <p>Проверки:
 * <ol>
 *     <li>перевод адресов в смещения образа ({@code offsetForAddress});</li>
 *     <li>полная сборка с биосом biosV1.4: зоны вне сборки (заголовок, фронт
 *         системы, зона между биосом и ступенью) обязаны побайтно совпасть
 *         с текущей базой {@code spmx_cpm_sys.bin}, а блок биоса - с
 *         транслированным входом. Сама база контролируется структурой
 *         информационного заголовка (непустая зона загрузчика 00h..09h,
 *         JMP 0E420h, DPB CP/M 2.2, контрольная сумма), парой байтов
 *         загрузчика (+1) и размером - замена базы правки теста не
 *         требует;</li>
 *     <li>ячейки DW ступеней: boot2.1 несёт адреса и размеры Cursor/Boot2.2,
 *         boot2.2 - адрес входа биоса и раскладку окна чтения;</li>
 *     <li>заполнение хвостов E5 и области данных пустой базы;</li>
 *     <li>размещение постороннего биоса (стаб) на своём месте; эталонные
 *         байты за его концом не затираются - это задокументированное
 *         поведение сборщика;</li>
 *     <li>хвост биоса в резерве {@code DS} не теряется;</li>
 *     <li>сборка без явного биоса: ресурсный biosV1.6.ASM ложится дословно,
 *         отчёт называет источник;</li>
 *     <li>отказы: биос ниже читаемого окна, отсутствующий файл, ошибки
 *         трансляции; испорченный заголовок базы - нулевая зона загрузчика
 *         или несходящаяся контрольная сумма. Тело биоса за FFFFh отсекается
 *         самим ассемблером (заворот страницы даёт дыры);</li>
 *     <li>исходник в UTF-8 вместо KOI8-R отвергается с подсказкой.</li>
 * </ol>
 *
 * @author -=AVSh=-
 */
public final class CpmImageBuilderSelfTest {

    private static final Charset ASM_CHARSET = Charset.forName("KOI8-R");
    private static final String REFERENCE    = "src/main/resources/data/spmx_cpm_sys.bin";
    private static final String BUILDER_DIR  = "src/test/resources/tools/builder";
    private static final String BIOS14       = "src/test/resources/asm/biosV1.4.ASM";

    /** Неизменный информационный заголовок диска. */
    private static final int HEADER_SIZE = 0x20;
    /** Смещение ступени boot2.1 в образе; адреса в системе у неё нет. */
    private static final int STAGE_OFFSET      = 0x4C00;
    private static final int STAGE_SECTOR_SIZE = 0x400;
    /** Размер системной зоны. */
    private static final int SYSTEM_ZONE_SIZE = 20480;
    /** База системного окна: адрес минус база даёт смещение в образе. */
    private static final int SYSTEM_BASE = 0xC300;

    private static int passed = 0;
    private static int failed = 0;

    /**
     * Конструктор.
     */
    private CpmImageBuilderSelfTest() {
        //
    }

    /**
     * Вся последовательность проверок сборщика: общая для main() и прогона под JUnit.
     *
     * @throws Exception если эталон или ресурсы не читаются
     */
    private static void runChecks() throws Exception {
        offsetMapping();
        final byte[] reference = Files.readAllBytes(Paths.get(REFERENCE));
        e2eBuild(reference);
        resourceBios();
        stubPlacement(reference);
        badHeader(reference);
        belowWindow();
        missingFile();
        badSource();
        dsTailKept();
        foreignEncodingRejected();
    }

    /**
     * Точка входа: протокол приёмки в консоль и код возврата для запуска вручную.
     *
     * @param args не используются
     * @throws Exception если эталон или ресурсы не читаются
     */
    public static void main(final String[] args) throws Exception {
        runChecks();
        System.out.printf("passed=%d failed=%d%n", passed, failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    /**
     * Прогон под JUnit: те же проверки, любая неудача даёт AssertionError.
     *
     * @throws Exception если эталон или ресурсы не читаются
     */
    @Test
    void selfChecksPass() throws Exception {
        runChecks();
        assertEquals(0, failed);
    }

    /**
     * Перевод адресов дополнительной страницы в смещения образа: окно
     * ПЗУ-загрузчика, система CP/M и адреса вне обоих окон.
     */
    private static void offsetMapping() {
        check(CpmImageBuilder.offsetForAddress(0xE420) == 0x20,   "E420h -> 0020h (boot1)");
        check(CpmImageBuilder.offsetForAddress(0xE800) == 0x400,  "E800h -> 0400h (ступень в ОЗУ)");
        check(CpmImageBuilder.offsetForAddress(0xF7FF) == 0x13FF, "F7FFh -> 13FFh (конец окна ПЗУ)");
        check(CpmImageBuilder.offsetForAddress(0xF800) == 0x3500, "F800h -> 3500h (система)");
        check(CpmImageBuilder.offsetForAddress(0xC300) == 0,      "C300h -> 0000h (база)");
        check(CpmImageBuilder.offsetForAddress(0xC400) == 0x100,  "C400h -> 0100h");
        check(CpmImageBuilder.offsetForAddress(0xDA00) == 0x1700, "DA00h -> 1700h (биос)");
        check(CpmImageBuilder.offsetForAddress(0xE39A) == 0x209A, "E39Ah -> 209Ah");
        check(CpmImageBuilder.offsetForAddress(0xFFFF) == 0x3CFF, "FFFFh -> 3CFFh (конец окна)");
        check(CpmImageBuilder.offsetForAddress(0xC2FF) == -1,     "C2FFh - вне окон");
        check(CpmImageBuilder.offsetForAddress(0) == -1,          "0000h - вне окон");
    }

    /**
     * Полная сборка с эталонным биосом biosV1.4 и сверка нетронутых зон
     * с эталоном.
     *
     * @param reference эталонный фрагмент системных дорожек
     * @throws IOException если ресурс не читается
     */
    private static void e2eBuild(final byte[] reference) throws IOException {
        final Asm8080.Result bios = assemble(BIOS14);
        final Path out = Files.createTempFile(Paths.get("target"), "spmx-selftest-", ".odi");
        final String report = CpmImageBuilder.buildSystem(new File(BIOS14), out.toFile());
        final byte[] image = Files.readAllBytes(out);

        final int biosOffset = bios.getOrigin() - SYSTEM_BASE;
        final int biosEnd = biosOffset + bios.getImage().length;
        check(reference.length == SYSTEM_ZONE_SIZE,
                "база ресурса - ровно системная зона (20 480 байтов)");
        check(image.length == 819_200, "полный образ - полная дискета 800К (819 200 байтов)");
        zoneEquals(image, reference, 0, HEADER_SIZE, "заголовок не тронут");
        zoneEquals(image, reference, 0x100, biosOffset, "фронт системы до биоса не тронут");
        zoneEqualsExact(image, bios.getImage(), biosOffset, biosEnd,
                "блок биоса лёг по своему смещению дословно");
        zoneEquals(image, reference, biosEnd, STAGE_OFFSET, "зона между биосом и ступенью");

        // Хвост ступени до конца сектора и вся область данных - E5.
        final byte[][] parts = stageParts();
        final int stageLen = parts[0].length + parts[1].length + parts[2].length;
        filledWith(image, STAGE_OFFSET + stageLen, STAGE_OFFSET + STAGE_SECTOR_SIZE,
                (byte) 0xE5, "хвост сектора ступени заполнен E5");
        filledWith(image, SYSTEM_ZONE_SIZE, image.length, (byte) 0xE5,
                "область данных пустой базы заполнена E5");

        // Контрольные точки: КС заголовка и пара байтов загрузчика.
        int sum = 0x66;
        for (int i = 0; i < 0x1F; i++) {
            sum += image[i] & 0xFF;
        }
        check((image[0x1F] & 0xFF) == (sum & 0xFF), "контрольная сумма заголовка сходится");
        check((image[0x13FF] & 0xFF) == ((image[0x13FE] + 1) & 0xFF),
                "пара байтов загрузчика (+1) на 13FEh/13FFh");
        // Информационный заголовок как структура: блок загрузчика (JMP
        // обязателен, остальное - служебное от Ориона, лишь бы не нули),
        // физика диска, DPB CP/M 2.2 и контрольная сумма - константы
        // формата 800К.
        check((image[0x00] & 0xFF) == 0xC3 && (image[0x01] & 0xFF) == 0x20
                        && (image[0x02] & 0xFF) == 0xE4,
                "заголовок: JMP 0E420h в зоне загрузчика");
        int nonZero = 0;
        for (int i = 0; i <= 9; i++) {
            nonZero |= image[i] & 0xFF;
        }
        check(nonZero != 0, "зона загрузчика 00h..09h не нулевая (нули = несистемный диск)");
        check(image[0x0A] == 3 && image[0x0B] == 1
                        && word(image, 0x0C) == 5 && word(image, 0x0E) == 80,
                "физика диска: сектор 1024 (код 3), 2 стороны, 5 секторов, 80 дорожек");
        check(word(image, 0x10) == 40 && image[0x12] == 4 && image[0x13] == 0x0F
                        && image[0x14] == 0 && word(image, 0x15) == 388
                        && word(image, 0x17) == 127,
                "DPB: SPT=40, BSH=4, BLM=0Fh, EXM=0, DSM=388, DRM=127");
        check(word(image, 0x19) == 0xC0 && word(image, 0x1B) == 32
                        && word(image, 0x1D) == 4,
                "DPB: ALV=00C0h, CKS=32 (=(DRM+1)/4), OFF=4");
        check(report.contains("Контрольная сумма"), "отчёт сообщает о контрольной сумме");
        check(report.contains("Пара байтов загрузчика"), "отчёт сообщает о паре байтов");

        // Фрагментный режим: результат обязан совпасть с началом полного
        // образа и иметь размер ресурсного эталона.
        final Path frag = Files.createTempFile(Paths.get("target"), "spmx-frag-", ".bin");
        CpmImageBuilder.buildSystem(new File(BIOS14), frag.toFile(), true);
        final byte[] fragment = Files.readAllBytes(frag);
        check(fragment.length == SYSTEM_ZONE_SIZE, "фрагмент занимает ровно системную зону");
        check(Arrays.equals(fragment, Arrays.copyOfRange(image, 0, SYSTEM_ZONE_SIZE)),
                "фрагмент побайтно равен началу полного образа");

        dwCells(image, stageLen, parts, bios.getOrigin());
    }

    /**
     * Ячейки DW в ступенях: восемь байтов перед Cursor в boot2.1 (адреса и
     * размеры) и три ячейки в хвосте Boot2.2 (вход биоса и раскладка окна).
     *
     * @param image      собранный образ
     * @param stageLen   суммарная длина ступени
     * @param parts      бинарники boot2.1, Cursor, Boot2.2
     * @param biosOrigin адрес входа биоса
     */
    private static void dwCells(final byte[] image, final int stageLen,
                                final byte[][] parts, final int biosOrigin) {
        final byte[] stage = Arrays.copyOfRange(image, STAGE_OFFSET, STAGE_OFFSET + stageLen);
        // Адреса и размеры ячеек в собранном образе пишет сборщик, дефолты исходников -
        // формальность: чтобы ступень собиралась и сама по себе. Поэтому boot2.1
        // сравнивается с копией, где его ячейки обнулены, а значения проверяются
        // отдельными сверками ниже - иначе рост Cursor требовал бы править дефолт.
        check(Arrays.equals(withoutCells(Arrays.copyOfRange(stage, 0, parts[0].length),
                                         parts[0].length - 8, 8),
                            withoutCells(parts[0], parts[0].length - 8, 8)),
                "ступень начинается с кода boot2.1 (ячейки размеров заполняет сборщик)");
        // Cursor ищется в ступени своим кодом: сразу за ним лежит Boot2.2,
        // а 8 байтов перед ним - ячейки ADRCUR/ADRBT2/LNCCUR/LNCBT2.
        final int cursorAt = indexOf(stage, parts[1]);
        check(cursorAt > 0, "Cursor найден в ступени после кода boot2.1");
        if (cursorAt > 0) {
            check(word(stage, cursorAt - 8) == 0xD400, "ADRCUR = D400h");
            check(word(stage, cursorAt - 6) == 0xC000, "ADRBT2 = C000h");
            check(word(stage, cursorAt - 4) == parts[1].length,
                    "LNCCUR = фактическому размеру Cursor (" + parts[1].length + ")");
            check(word(stage, cursorAt - 2) == parts[2].length,
                    "LNCBT2 = фактическому размеру Boot2.2 (" + parts[2].length + ")");
            check(Arrays.equals(
                            withoutCells(Arrays.copyOfRange(stage, cursorAt + parts[1].length, stage.length),
                                         parts[2].length - 6, 2),
                            withoutCells(parts[2], parts[2].length - 6, 2)),
                    "Boot2.2 лежит за Cursor без сдвигов (ADBIO заполняет сборщик)");
            final int tail = parts[2].length - 6;
            check(word(parts[2], tail) == biosOrigin, "ADBIO в Boot2.2 = адресу входа биоса");
            check(word(parts[2], tail + 2) == 0xCB00, "ADLDS = CB00h");
            check(word(parts[2], tail + 4) == 0x800, "OFSLD = 0800h");
        }
    }

    /**
     * Посторонний биос (стаб): кладётся по своему ORG, эталонные байты за его
     * концом сборщик не затирает (поведение задокументировано в javadoc).
     *
     * @param reference эталонный фрагмент системных дорожек
     * @throws IOException если временные файлы не создаются
     */
    private static void stubPlacement(final byte[] reference) throws IOException {
        final String source = "\tORG  0DB00h\n\tDB   11h,22h,33h,44h,55h,66h,77h,88h\n";
        final Path src = Files.createTempFile(Paths.get("target"), "spmx-stub-", ".asm");
        Files.write(src, source.getBytes(ASM_CHARSET));
        final Path out = Files.createTempFile(Paths.get("target"), "spmx-stub-", ".odi");
        CpmImageBuilder.buildSystem(src.toFile(), out.toFile());
        final byte[] image = Files.readAllBytes(out);
        final int stubOffset = 0xDB00 - SYSTEM_BASE;
        final byte[] stub = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, (byte) 0x88};
        zoneEqualsExact(image, stub, stubOffset, stubOffset + stub.length,
                "тело стаба лежит по своему смещению");
        zoneEquals(image, reference, stubOffset + stub.length, STAGE_OFFSET,
                "эталонные байты за концом стаба не затёрты");
        Files.deleteIfExists(src);
        Files.deleteIfExists(out);
    }

    /**
     * Проверка эталона: нулевая зона загрузчика 00h..09h и несходящаяся
     * контрольная сумма заголовка отвергаются до сборки.
     *
     * @param reference эталонный фрагмент системных дорожек
     */
    private static void badHeader(final byte[] reference) {
        final byte[] noLoader = reference.clone();
        Arrays.fill(noLoader, 0, 10, (byte) 0);
        try {
            CpmImageBuilder.checkHeader(noLoader, new StringBuilder());
            fail("нулевая зона загрузчика обязана быть отвергнута");
        } catch (final IllegalStateException e) {
            check(e.getMessage().contains("несистемн"),
                    "отказ нулевой зоны загрузчика честно назван несистемным диском: "
                            + e.getMessage());
        }
        final byte[] badSum = reference.clone();
        badSum[0x10] ^= 1;
        try {
            CpmImageBuilder.checkHeader(badSum, new StringBuilder());
            fail("несходящаяся контрольная сумма обязана быть отвергнута");
        } catch (final IllegalStateException e) {
            check(e.getMessage().contains("контрольная сумма"),
                    "отказ контрольной суммы назван честно: " + e.getMessage());
        }
    }

    /**
     * Биос с ORG ниже окна, читаемого boot2.2 (0800h над базой), отвергается.
     */
    private static void belowWindow() throws IOException {
        final String source = "\tORG  0C500h\n\tRET\n";
        final Path src = Files.createTempFile(Paths.get("target"), "spmx-low-", ".asm");
        Files.write(src, source.getBytes(ASM_CHARSET));
        final Path out = Files.createTempFile(Paths.get("target"), "spmx-low-", ".odi");
        try {
            CpmImageBuilder.buildSystem(src.toFile(), out.toFile());
            fail("биос ниже окна обязан быть отвергнут");
        } catch (final IllegalArgumentException e) {
            check(e.getMessage().contains("ниже окна"),
                    "отказ биоса ниже окна содержит пояснение: " + e.getMessage());
        }
        Files.deleteIfExists(src);
        Files.deleteIfExists(out);
    }

    /**
     * Сборка без явного биоса: ресурсный {@code biosV1.6.ASM} из каталога
     * сборщика ложится дословно, отчёт называет источник.
     */
    private static void resourceBios() throws IOException {
        final Path out = Files.createTempFile(Paths.get("target"), "spmx-res-", ".odi");
        final String report = CpmImageBuilder.buildSystem(out.toFile());
        final byte[] image = Files.readAllBytes(out);
        final Asm8080.Result bios = assemble(BUILDER_DIR + "/biosV1.6.ASM");
        final int biosOffset = bios.getOrigin() - SYSTEM_BASE;
        check(image.length == 819_200, "ресурсная сборка - полная дискета 800К");
        zoneEqualsExact(image, bios.getImage(), biosOffset,
                biosOffset + bios.getImage().length,
                "ресурсный биос лёг дословно (" + Integer.toHexString(bios.getOrigin())
                        + "h.." + Integer.toHexString(
                                bios.getOrigin() + bios.getImage().length - 1) + "h)");
        check(report.contains("биос (biosV1.6.ASM):"), "отчёт называет источник биоса");
        Files.deleteIfExists(out);
    }

    /**
     * Отсутствующий исходник биоса даёт IOException, а не тихий сбой.
     */
    private static void missingFile() throws IOException {
        final Path out = Files.createTempFile(Paths.get("target"), "spmx-miss-", ".odi");
        try {
            CpmImageBuilder.buildSystem(new File("нет_такого_биоса.asm"), out.toFile());
            fail("отсутствующий биос обязан дать IOException");
        } catch (final IOException e) {
            check(true, "отсутствующий биос даёт IOException");
        }
        Files.deleteIfExists(out);
    }

    /**
     * Невозможный исходник даёт понятный отказ трансляции.
     */
    private static void badSource() throws IOException {
        final String source = "\tJUNK ???\n";
        final Path src = Files.createTempFile(Paths.get("target"), "spmx-bad-", ".asm");
        Files.write(src, source.getBytes(ASM_CHARSET));
        final Path out = Files.createTempFile(Paths.get("target"), "spmx-bad-", ".odi");
        try {
            CpmImageBuilder.buildSystem(src.toFile(), out.toFile());
            fail("ошибки ассемблера обязаны отвергнуть сборку");
        } catch (final IllegalArgumentException e) {
            check(e.getMessage().contains("ошибки ассемблирования"),
                    "отказ ошибочной трансляции назван честно: " + e.getMessage());
        }
        Files.deleteIfExists(src);
        Files.deleteIfExists(out);
    }

    /**
     * Хвост исходника после резерва {@code DS} ложится на своё смещение:
     * счётчик адреса не должен отставать от занятого места.
     */
    private static void dsTailKept() throws Exception {
        final Asm8080.Result result = Asm8080.assemble(
                "\tORG  0C300h\n\tDS   5\n\tDB   0AAh\n", ASM_CHARSET);
        check(result.isOk(), "исходник с резервом DS собирается: " + result.getErrors());
        final byte[] image = result.getImage();
        filledWith(image, 0, 5, (byte) 0, "резерв DS заполнен нулями");
        check(image[5] == (byte) 0xAA, "байт после DS лёг на своё смещение (хвост не потерян)");
    }

    /**
     * Исходник в UTF-8 при KOI8-R отвергается с подсказкой, а не
     * превращается в мусорный образ.
     */
    private static void foreignEncodingRejected() throws IOException {
        final String source = "\tORG  0C300h\n\tDB   'юа'\n";
        final Path src = Files.createTempFile(Paths.get("target"), "spmx-utf8-", ".asm");
        Files.write(src, source.getBytes(StandardCharsets.UTF_8));
        final Path out = Files.createTempFile(Paths.get("target"), "spmx-utf8-", ".odi");
        try {
            CpmImageBuilder.buildSystem(src.toFile(), out.toFile());
            fail("исходник в UTF-8 обязан быть отвергнут");
        } catch (final Asm8080.UsageError e) {
            check(e.getMessage().contains("--enc utf-8"),
                    "отказ называет кодировку исходника: " + e.getMessage());
        } finally {
            Files.deleteIfExists(src);
            Files.deleteIfExists(out);
        }
    }

    /**
     * Собирает три части ступени из ресурсов: boot2.1, Cursor, Boot2.2 -
     * независимо от сборщика, для сверки его результатов.
     *
     * @return массив из трёх бинарников
     * @throws IOException если ресурс не читается
     */
    private static byte[][] stageParts() throws IOException {
        return new byte[][]{
                assemble(BUILDER_DIR + "/boot2.1.ASM").getImage(),
                assemble(BUILDER_DIR + "/Cursor.ASM").getImage(),
                assemble(BUILDER_DIR + "/boot2.2.ASM").getImage()};
    }

    /**
     * Транслирует файл исходника (KOI8-R).
     *
     * @param path путь к исходнику
     * @return результат трансляции
     * @throws IOException если файл не читается
     */
    private static Asm8080.Result assemble(final String path) throws IOException {
        final Asm8080.Result result = Asm8080.assemble(
                Asm8080.readSource(Files.readAllBytes(Paths.get(path)), ASM_CHARSET, path),
                ASM_CHARSET);
        if (!result.isOk()) {
            throw new IllegalStateException("самопроверка не смогла собрать " + path);
        }
        return result;
    }

    /**
     * Сверяет зону образа с эталоном.
     *
     * @param image собранный образ
     * @param ref   эталон
     * @param from  начало зоны
     * @param to    конец зоны (не включается)
     * @param what  название зоны для отчёта
     */
    private static void zoneEquals(final byte[] image, final byte[] ref,
                                   final int from, final int to, final String what) {
        if (Arrays.equals(Arrays.copyOfRange(image, from, to),
                Arrays.copyOfRange(ref, from, to))) {
            check(true, what);
        } else {
            int at = from;
            while ((at < to) && (image[at] == ref[at])) {
                at++;
            }
            fail(String.format("%s: первое расхождение в байте %d (%02Xh вместо %02Xh)",
                    what, at, image[at], ref[at]));
        }
    }

    /**
     * Сверяет зону образа с готовым массивом байтов.
     *
     * @param image собранный образ
     * @param bytes ожидаемое содержимое
     * @param from  начало зоны
     * @param to    конец зоны (не включается)
     * @param what  название зоны для отчёта
     */
    private static void zoneEqualsExact(final byte[] image, final byte[] bytes,
                                        final int from, final int to, final String what) {
        if (Arrays.equals(Arrays.copyOfRange(image, from, to), bytes)) {
            check(true, what);
        } else {
            fail(what);
        }
    }

    /**
     * Проверяет, что зона образа заполнена заданным байтом.
     *
     * @param image собранный образ
     * @param from  начало зоны
     * @param to    конец зоны (не включается)
     * @param value ожидаемый байт
     * @param what  название зоны для отчёта
     */
    private static void filledWith(final byte[] image, final int from, final int to,
                                   final byte value, final String what) {
        for (int i = from; i < to; i++) {
            if (image[i] != value) {
                fail(String.format("%s: байт %d = %02Xh вместо %02Xh",
                        what, i, image[i], value));
                return;
            }
        }
        check(true, what);
    }

    /**
     * Слово (little-endian) из массива.
     *
     * @param data     массив
     * @param position позиция слова
     * @return значение слова
     */
    private static int word(final byte[] data, final int position) {
        return (data[position] & 0xFF) | ((data[position + 1] & 0xFF) << 8);
    }

    /**
     * Поиск первого вхождения массива в массив.
     *
     * @param where где искать
     * @param what  что искать
     * @return индекс первого байта вхождения или −1
     */
    private static int indexOf(final byte[] where, final byte[] what) {
        for (int i = 0; i <= where.length - what.length; i++) {
            int j = 0;
            while ((j < what.length) && (where[i + j] == what[j])) {
                j++;
            }
            if (j == what.length) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Копия байтов с обнулённым участком: им выравнивают ячейки, значения которых в
     * собранном образе ставит {@code CpmImageBuilder}, чтобы сравнение кода не
     * зависело от дефолта в исходнике ступени.
     *
     * @param data   исходные байты (не изменяются)
     * @param from   первый байт участка
     * @param length длина участка
     * @return копия с нулями на месте участка
     */
    private static byte[] withoutCells(final byte[] data, final int from, final int length) {
        final byte[] copy = data.clone();
        Arrays.fill(copy, from, from + length, (byte) 0);
        return copy;
    }

    /**
     * Засчитывает успешную проверку.
     *
     * @param condition условие успеха
     * @param what      название проверки
     */
    private static void check(final boolean condition, final String what) {
        if (condition) {
            passed++;
            System.out.println("OK   " + what);
        } else {
            fail(what);
        }
    }

    /**
     * Засчитывает проваленную проверку.
     *
     * @param what название проверки
     */
    private static void fail(final String what) {
        failed++;
        System.out.println("FAIL " + what);
    }
}
