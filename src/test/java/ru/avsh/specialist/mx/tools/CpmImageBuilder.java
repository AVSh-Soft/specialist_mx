package ru.avsh.specialist.mx.tools;

import ru.avsh.specialist.mx.cpm.CpmSystemTracks;
import ru.avsh.specialist.mx.cpm.DiskProfile;
import ru.avsh.specialist.mx.cpm.DiskProfileFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Сборщик загрузочного образа CP/M «Специалиста MX» — тестовая утилита.
 *
 * <p>База — эталонный фрагмент системных дорожек {@code data/spmx_cpm_sys.bin}
 * из ресурсов (его же читает {@link CpmSystemTracks}): данные с дисков
 * не вытаскиваются. Биос и ступени (boot1, boot2.1, Cursor, boot2.2) собираются
 * из того же каталога ресурсов.</p>
 *
 * <p>Раскладка образа: {@code 0000h} — информационный заголовок диска
 * (контрольная сумма, DPB, JMP на {@code 0E420h}); {@code 0020h} — ступень
 * boot1; {@code 0800h} — биос в окне чтения boot2.2; {@code 4C00h} — ступень
 * boot2.1 с Cursor и Boot2.2; с {@code 5000h} — каталог из базы.</p>
 *
 * <p>Ступени параметризуются ячейками DW в хвостах: сборщик подставляет
 * в boot2.1 адреса и размеры Cursor/Boot2.2, в boot2.2 — адрес входа биоса.
 * Базу биоса в образе сборщик вычисляет из ячеек {@code ADLDS}/{@code OFSLD}.</p>
 *
 * <p>Пара байтов загрузчика на {@code 13FEh}/{@code 13FFh} проверяется и
 * называется в отчёте, но молча не чинится. Запуск:
 * {@code CpmImageBuilder [--fragment] [bios.asm] [выходной.файл]}; по умолчанию
 * пишется {@code system-built.odi}, ключ {@code --fragment} ограничивает
 * результат системной зоной (20 480 байт). Исходник в UTF-8 вместо KOI8-R
 * сборка отвергает.</p>
 *
 * @author -=AVSh=-
 */
public final class CpmImageBuilder {

    /** Кодировка исходников ассемблера — та же, что по умолчанию в CLI {@code Asm8080}. */
    private static final Charset ASM_CHARSET = Charset.forName("KOI8-R");

    /** Каталог ресурсов с исходниками ступеней загрузчика. */
    private static final String BUILDER_DIR   = "src/test/resources/tools/builder";
    private static final String BOOT1_SOURCE  = "boot1.ASM"  ;
    private static final String BOOT21_SOURCE = "boot2.1.ASM";
    private static final String CURSOR_SOURCE = "Cursor.ASM" ;
    private static final String BOOT22_SOURCE = "boot2.2.ASM";

    /** Ресурсный биос по умолчанию (SGcpm1.4; баннер внутри - Bios V1.06). */
    private static final String BIOS_SOURCE   = "biosV1.6.ASM";

    /** Ключ CLI режима фрагмента: результат - только системная зона. */
    private static final String FRAGMENT_KEY = "--fragment";

    /** Окно загрузчика ПЗУ: первые 0x1400 байт образа читаются в буфер 0xE400. */
    private static final int BOOT_WINDOW_BASE  = 0xE400;
    private static final int BOOT_WINDOW_LIMIT = 0xF7FF;

    /** Адрес ступени boot1; информационный заголовок занимает первые 32 байта. */
    private static final int BOOT1_ADDRESS    = 0xE420;
    private static final int HEADER_SIZE      = 0x20  ;
    private static final int BOOT_BLOCK_SIZE  = 0x100 ;

    /** Смещение ступени boot2.1: сектор 5 дорожки 1 второй стороны, 1 КБ. */
    private static final int STAGE_OFFSET      = 0x4C00;
    private static final int STAGE_SECTOR_SIZE = 0x400 ;

    /** Размер системной зоны «Специалиста MX». */
    private static final int SYSTEM_ZONE_SIZE = 20480;

    /** Байт «свободно». */
    private static final int FREE_BYTE = 0xE5;

    /** Константа контрольной суммы информационного заголовка. */
    private static final int HEADER_CHECKSUM_SEED = 0x66;

    /** Переход JMP 0E420h в первых трёх байтах заголовка. */
    private static final byte[] HEADER_JMP = {(byte)0xC3, 0x20, (byte)0xE4};

    /**
     * Раскладка системного окна из собранного boot2.2: [0] - база
     * (ADLDS - OFSLD, обычно 0xC300), [1] - начало читаемого ступенью окна
     * (OFSLD). Вычисляется один раз при инициализации класса, поэтому
     * размещение биоса вшито в логику boot2.2 - как в исходнике, так и здесь.
     */
    private static final int[] BOOT22_MAPPING = resolveBoot22Mapping();

    /** База системного окна: адрес минус это значение даёт смещение в образе. */
    private static final int SYSTEM_BASE = BOOT22_MAPPING[0];

    /** Начало окна, читаемого boot2.2 (ячейка OFSLD): ниже него биосу делать нечего. */
    private static final int LOADER_WINDOW_OFFSET = BOOT22_MAPPING[1];

    /**
     * Конструктор.
     */
    private CpmImageBuilder() {
        //
    }

    /**
     * Точка входа CLI: биос и (необязательно) выходной файл; ключ
     * {@code --fragment} выбирает режим фрагмента системной зоны.
     *
     * @param args {@code [--fragment] [bios.asm] [выходной.файл]}
     * @throws Exception если сборка не удалась
     */
    public static void main(final String[] args) throws Exception {
        try {
            runMain(args);
        } catch (final IllegalArgumentException | Asm8080.UsageError e) {
            System.err.println("ОШИБКА: " + e.getMessage());
            System.exit(1);
        }
    }

    private static void runMain(final String[] args) throws IOException {
        boolean fragment = false;
        int first = 0;
        if ((args.length > 0) && FRAGMENT_KEY.equals(args[0])) {
            fragment = true;
            first = 1;
        }
        final int rest = args.length - first;
        if (rest > 2) {
            System.out.println("Использование: CpmImageBuilder [--fragment] [bios.asm] [выходной.файл]");
            System.out.println("  Без биоса собирается ресурсный " + BIOS_SOURCE + ";");
            System.out.println("  база - ресурс spmx_cpm_sys.bin, ступени - ресурсы tools/builder,");
            System.out.println("  наружу передаётся только внешний исходник биоса.");
            System.out.println("  По умолчанию собирается полный образ (system-built.odi); ключ");
            System.out.println("  " + FRAGMENT_KEY + " оставляет только системную зону, 20480 байт (system-built.bin), -");
            System.out.println("  готовый фрагмент на замену эталонному в ресурсах.");
            System.exit(1);
        }
        final File out = (rest == 2)
                ? new File(args[first + 1])
                : new File(fragment ? "system-built.bin" : "system-built.odi");
        System.out.print((rest == 0)
                ? buildSystem(out, fragment)
                : buildSystem(new File(args[first]), out, fragment));
    }

    /** Полный образ с ресурсным биосом; см. {@link #buildSystem(File, File, boolean)}. */
    public static String buildSystem(final File out) throws IOException {
        return buildSystem(out, false);
    }

    /** Образ или фрагмент с ресурсным биосом; см. {@link #buildSystem(File, File, boolean)}. */
    public static String buildSystem(final File out,  final boolean fragment) throws IOException {
        return buildSystem(new File(BUILDER_DIR, BIOS_SOURCE), out, fragment);
    }

    /** Полный образ с внешним биосом; см. {@link #buildSystem(File, File, boolean)}. */
    public static String buildSystem(final File biosSource, final File out) throws IOException {
        return buildSystem(biosSource, out, false);
    }

    /**
     * Собирает загрузочный образ или фрагмент системной зоны: эталон из
     * ресурсов, поверх него — boot1, ступень boot2.1 (с приложенными Cursor
     * и Boot2.2) и биос из внешнего исходника.
     *
     * <p>Режим фрагмента оставляет только системную зону (20 480 байт, форма
     * ресурсного эталона {@code spmx_cpm_sys.bin}): все записи сборщика лежат
     * внутри неё, поэтому остальной поток общий.</p>
     *
     * @param biosSource исходник биоса (внешний файл, KOI8-R)
     * @param out        файл для результата
     * @param fragment   {@code true} - результат ограничен системной зоной
     * @return текстовый отчёт о проделанной работе
     * @throws IOException              если ресурс или исходник не читаются,
     *                                  либо трансляция не удалась
     * @throws IllegalArgumentException если нарушены рамки раскладки (ORG,
     *                                  размер, пересечение областей)
     */
    public static String buildSystem(final File biosSource, final File out, final boolean fragment) throws IOException {
        final byte[] base  = CpmSystemTracks.blankImage(DiskProfile.SPECIALIST_MX);
        final byte[] image = fragment ? Arrays.copyOf(base, SYSTEM_ZONE_SIZE) : base;

        final StringBuilder report = new StringBuilder();
        checkHeader(image,  report);

        // 1. boot1: заголовок 32 байта, дальше - код и заполнение E5 до 256.
        final Asm8080.Result boot1 = assemble(new File(BUILDER_DIR, BOOT1_SOURCE));
        if (boot1.getOrigin() != BOOT1_ADDRESS) {
            throw new IllegalArgumentException(String.format(
                    "boot1: ORG=%04Xh вместо %04Xh",
                    boot1.getOrigin(), BOOT1_ADDRESS));
        }
        final int boot1Limit = BOOT_BLOCK_SIZE - HEADER_SIZE;
        if (boot1.getImage().length > boot1Limit) {
            throw new IllegalArgumentException(String.format(
                    "boot1: %d байтов не помещаются в %d (32 байта уходят заголовку)",
                    boot1.getImage().length, boot1Limit));
        }
        overlay(image, HEADER_SIZE, boot1.getImage());
        Arrays.fill(image, HEADER_SIZE + boot1.getImage().length, BOOT_BLOCK_SIZE, (byte) FREE_BYTE);
        report.append(String.format("boot1: %04Xh, %d байтов -> смещение %d.%n",
                boot1.getOrigin(), boot1.getImage().length, HEADER_SIZE));

        // 2. Cursor - собирается как есть.
        final Asm8080.Result cursor = assemble(new File(BUILDER_DIR, CURSOR_SOURCE));

        // 3. Биос - внешний параметр или ресурс; смещение считает база из ячеек boot2.2.
        final Asm8080.Result bios = assemble(biosSource);
        final int biosOffset = bios.getOrigin() - SYSTEM_BASE;
        checkBiosPlacement(bios, biosOffset);
        report.append(String.format("биос (%s): %04Xh, %d байтов, конец %04Xh -> смещение %d.%n",
                biosSource.getName(),
                bios.getOrigin(), bios.getImage().length,
                bios.getOrigin() + bios.getImage().length - 1, biosOffset));

        // 4. boot2.2: ячейка ADBIO получает адрес входа биоса.
        final String boot22Text = patchDw(readText(new File(BUILDER_DIR, BOOT22_SOURCE)),
                "ADBIO", hex(bios.getOrigin()));
        final Asm8080.Result boot22 = assembleText(boot22Text, BOOT22_SOURCE);

        // 5. boot2.1: четыре ячейки получают реальные адреса и размеры.
        String boot21Text = readText(new File(BUILDER_DIR, BOOT21_SOURCE));
        boot21Text = patchDw(boot21Text, "ADRCUR", hex(cursor.getOrigin()));
        boot21Text = patchDw(boot21Text, "ADRBT2", hex(boot22.getOrigin()));
        boot21Text = patchDw(boot21Text, "LNCCUR", decimal(cursor.getImage().length));
        boot21Text = patchDw(boot21Text, "LNCBT2", decimal(boot22.getImage().length));
        final Asm8080.Result boot21 = assembleText(boot21Text, BOOT21_SOURCE);

        // 6. Ступень одним сектором: код boot2.1 + Cursor + Boot2.2.
        final byte[] stage = new byte[boot21.getImage().length + cursor.getImage().length + boot22.getImage().length];
        int tail = 0;
        tail = append(stage, tail, boot21.getImage());
        tail = append(stage, tail, cursor.getImage());
        tail = append(stage, tail, boot22.getImage());
        if (stage.length > STAGE_SECTOR_SIZE) {
            throw new IllegalArgumentException(String.format(
                    "ступень: %d байтов не помещаются в сектор %04Xh (%d)",
                    stage.length, STAGE_OFFSET, STAGE_SECTOR_SIZE));
        }
            overlay(image, STAGE_OFFSET, stage);
        Arrays.fill(image, STAGE_OFFSET + stage.length, STAGE_OFFSET + STAGE_SECTOR_SIZE, (byte) FREE_BYTE);
        report.append(String.format("ступень: boot2.1 %d + Cursor %d + Boot2.2 %d = %d байтов -> смещение %d.%n",
                boot21.getImage().length, cursor.getImage().length,
                boot22.getImage().length, stage.length, STAGE_OFFSET));

        // 7. Биос ложится в своё место (рамки уже проверены).
        overlay(image, biosOffset, bios.getImage());

        // 8. Контрольные отчёты: КС заголовка и пара байтов загрузчика.
        final int sum = headerChecksum(image);
        final int stored = image[HEADER_SIZE - 1] & 0xFF;
        if (sum != stored) {
            throw new IllegalStateException(String.format(
                    "контрольная сумма заголовка не сходится: %02Xh вместо %02Xh", sum, stored));
        }
        report.append(String.format("Контрольная сумма заголовка: %02Xh - сходится.%n", stored));
        report.append(loaderPairReport(image));
        Files.write(out.toPath(), image);
        report.append(String.format("%s записан: %s (%d байт).%n",
                fragment ? "Фрагмент системной зоны" : "Образ", out.getPath(), image.length));
        return report.toString();
    }

    /**
     * Проверка эталона: непустая зона загрузчика 00h..09h, переход JMP 0E420h
     * и контрольная сумма информационного заголовка.
     *
     * @param image  образ-база
     * @param report куда дописать результат проверки
     * @throws IllegalStateException если эталон испорчен
     */
    static void checkHeader(final byte[] image, final StringBuilder report) {
        int nonZero = 0;
        for (int i = 0; i <= 9; i++) {
            nonZero |= image[i] & 0xFF;
        }
        if (nonZero == 0) {
            // Проверка нулей впереди JMP: нулевой блок загрузки - признак
            // несистемного диска, а не отдельного испорченного байта.
            throw new IllegalStateException(
                    "в эталоне зона загрузчика 00h..09h нулевая - это несистемный диск");
        }
        for (int i = 0; i < HEADER_JMP.length; i++) {
            if (image[i] != HEADER_JMP[i]) {
                throw new IllegalStateException(String.format(
                        "в эталоне нет перехода на 0E420h: байт %d = %02Xh", i, image[i]));
            }
        }
        final int stored = image[HEADER_SIZE - 1] & 0xFF;
        final int sum = headerChecksum(image);
        if (sum != stored) {
            throw new IllegalStateException(String.format(
                    "контрольная сумма заголовка эталона не сходится: %02Xh вместо %02Xh",
                    sum, stored));
        }
        report.append("Информационный заголовок эталона: JMP 0E420h, зона загрузчика не нулевая, контрольная сумма ")
              .append(String.format("%02Xh.%n", stored));
    }

    /**
     * Контрольная сумма информационного заголовка: младший байт арифметической
     * суммы байтов 00h..1Eh плюс константа 66h.
     *
     * @param image образ
     * @return ожидаемое значение байта 1Fh
     */
    private static int headerChecksum(final byte[] image) {
        int sum = HEADER_CHECKSUM_SEED;
        for (int i = 0; i < HEADER_SIZE - 1; i++) {
            sum += image[i] & 0xFF;
        }
        return sum & 0xFF;
    }

    /**
     * Отчёт о паре байтов загрузчика 13FEh/13FFh.
     *
     * @param image готовый образ
     * @return строка отчёта
     */
    private static String loaderPairReport(final byte[] image) {
        return DiskProfileFactory.hasLoaderPair(image)
                ? "Пара байтов загрузчика (13FEh/13FFh): сходится; ноль на 0D6FFh восстанавливает биос.\n"
                : "Пара байтов загрузчика (13FEh/13FFh): НЕ сходится - диск не стартует из RAMFOS.\n";
    }

    /**
     * Переводит адрес памяти машины в смещение образа. Окно загрузчика
     * (0xE400..0xF7FF) отображается на начало образа, система CP/M - на
     * окно чтения boot2.2 (адрес минус база от ячеек ADLDS/OFSLD).
     * Внимание: смещения 0100h..13FFh принадлежат обоим окнам сразу -
     * ПЗУ-загрузчик и boot2.2 видят одни и те же байты образа по-разному.
     *
     * @param address адрес загрузки
     * @return смещение в образе или −1, если адрес не переводится
     */
    public static int offsetForAddress(final int address) {
        if ((address >= BOOT_WINDOW_BASE) && (address <= BOOT_WINDOW_LIMIT)) {
            return address - BOOT_WINDOW_BASE;
        }
        if (address >= SYSTEM_BASE) {
            return address - SYSTEM_BASE;
        }
        return -1;
    }

    /**
     * Раскладка системного окна: база и начало читаемого окна - значения
     * ячеек {@code ADLDS}/{@code OFSLD} из собранного boot2.2.
     *
     * @return пара {база, начало окна}
     * @throws ExceptionInInitializerError если ресурс boot2.2 не читается
     */
    private static int[] resolveBoot22Mapping() {
        try {
            final Asm8080.Result boot22 = assemble(new File(BUILDER_DIR, BOOT22_SOURCE));
            return new int[]{dwValue(boot22, "ADLDS") - dwValue(boot22, "OFSLD"),
                             dwValue(boot22, "OFSLD")};
        } catch (final IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * Значение ячейки DW с заданной меткой: слово читается из собранного
     * бинарника по адресу метки. Символ из таблицы трансляции - это адрес
     * метки, а не содержимое ячейки, поэтому значение берётся из образа.
     *
     * @param result результат трансляции
     * @param label  имя метки ячейки
     * @return значение слова (little-endian)
     * @throws IllegalArgumentException если метки нет
     */
    private static int dwValue(final Asm8080.Result result, final String label) {
        return word(result.getImage(), symbol(result, label) - result.getOrigin());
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
     * Значение символа из таблицы трансляции.
     *
     * @param result результат трансляции
     * @param name   имя символа
     * @return значение
     * @throws IllegalArgumentException если символа нет
     */
    private static int symbol(final Asm8080.Result result, final String name) {
        final Integer value = result.getSymbols().get(name);
        if (value == null) {
            throw new IllegalArgumentException("в " + BOOT22_SOURCE + " нет символа " + name);
        }
        return value;
    }

    /**
     * Рамки размещения биоса: окно чтения boot2.2, отсутствие пересечений со
     * ступенями и конц системной зоны. Верхнюю границу страницы (FFFFh)
     * дополнительно держит сам ассемблер: тело, переходящее через конец
     * страницы, оборачивается и даёт ошибку трансляции.
     *
     * @param bios       собранный биос
     * @param biosOffset смещение биоса в образе
     * @throws IllegalArgumentException если рамки нарушены
     */
    private static void checkBiosPlacement(final Asm8080.Result bios, final int biosOffset) {
        final String title = "биос";
        if (biosOffset < LOADER_WINDOW_OFFSET) {
            throw new IllegalArgumentException(String.format(
                    "%s: адрес %04Xh ниже окна, читаемого ступенью boot2.2", title,
                    bios.getOrigin()));
        }
        if (biosOffset + bios.getImage().length > SYSTEM_ZONE_SIZE) {
            throw new IllegalArgumentException(String.format(
                    "%s: %d байтов от смещения %d выходят за системную зону (%d)",
                    title, bios.getImage().length, biosOffset, SYSTEM_ZONE_SIZE));
        }
        requireDisjoint(title, biosOffset, bios.getImage().length,
                "boot1", HEADER_SIZE, BOOT_BLOCK_SIZE - HEADER_SIZE);
        requireDisjoint(title, biosOffset, bios.getImage().length,
                "ступень boot2.1", STAGE_OFFSET, STAGE_SECTOR_SIZE);
    }

    /**
     * Запрет пересечения двух областей образа.
     *
     * @param title   название новой области
     * @param offset  смещение новой области
     * @param length  длина новой области
     * @param other   название занятой области
     * @param otherOffset смещение занятой области
     * @param otherLength длина занятой области
     * @throws IllegalArgumentException при пересечении
     */
    private static void requireDisjoint(final String title ,
                                        final    int offset,
                                        final    int length,
                                        final String other ,
                                        final    int otherOffset,
                                        final    int otherLength) {

        if ((offset < otherOffset + otherLength) && (otherOffset < offset + length)) {
            throw new IllegalArgumentException(String.format(
                    "%s: пересечение с %s (смещение %d, длина %d)",
                    title, other, otherOffset, otherLength));
        }
    }

    /**
     * Подставляет значение в ячейку DW с заданной меткой. Строка вида
     * {@code МЕТКА:DW значение ;комментарий} сохраняет всё после значения.
     *
     * @param source исходник
     * @param label  имя метки ячейки
     * @param value  новое значение в текстовой форме
     * @return исходник с подставленным значением
     * @throws IllegalArgumentException если строки с такой меткой нет
     */
    private static String patchDw(final String source, final String label, final String value) {
        final Pattern pattern = Pattern.compile(
                "(?m)^([ \\t]*" + Pattern.quote(label) + "\\s*:\\s*DW\\s+)[^\\s;]+");
        final Matcher matcher = pattern.matcher(source);
        if (!matcher.find()) {
            throw new IllegalArgumentException("нет ячейки DW " + label);
        }
        return matcher.replaceFirst("$1" + Matcher.quoteReplacement(value));
    }

    /** Шестнадцатеричное слово в форме {@code 0D400h}. */
    private static String hex(final int value) {
        return String.format("%04Xh", value & 0xFFFF);
    }

    /** Десятичное число в форме {@code 393d}. */
    private static String decimal(final int value) {
        return value + "d";
    }

    /**
     * Кладёт блок данных в образ со смещения.
     *
     * @param image  образ
     * @param offset смещение
     * @param data   данные
     */
    private static void overlay(final byte[] image, final int offset, final byte[] data) {
        System.arraycopy(data, 0, image, offset, data.length);
    }

    /**
     * Дописывает блок в конец массива-накопителя.
     *
     * @param target накопитель
     * @param tail   позиция записи
     * @param data   данные
     * @return новая позиция записи
     */
    private static int append(final byte[] target, final int tail, final byte[] data) {
        System.arraycopy(data, 0, target, tail, data.length);
        return tail + data.length;
    }

    /**
     * Читает текст исходника в KOI8-R.
     *
     * @param file файл
     * @return текст
     * @throws IOException если файл не читается
     * @throws Asm8080.UsageError если исходник записан в чужой кодировке
     */
    private static String readText(final File file) throws IOException {
        return Asm8080.readSource(Files.readAllBytes(file.toPath()), ASM_CHARSET, file.getName());
    }

    /**
     * Транслирует файл исходника, агрегируя ошибки ассемблера.
     *
     * @param file файл с исходником
     * @return результат трансляции
     * @throws IOException              если файл не читается
     * @throws IllegalArgumentException если трансляция дала ошибки
     * @throws Asm8080.UsageError       если исходник записан в чужой кодировке
     */
    private static Asm8080.Result assemble(final File file) throws IOException {
        return assembleText(readText(file), file.getName());
    }

    /**
     * Транслирует текст исходника, агрегируя ошибки ассемблера.
     *
     * @param source текст исходника
     * @param name   имя исходника для сообщений
     * @return результат трансляции
     * @throws IllegalArgumentException если трансляция дала ошибки
     */
    private static Asm8080.Result assembleText(final String source, final String name) {
        final Asm8080.Result result = Asm8080.assemble(source, ASM_CHARSET);
        if (!result.isOk()) {
            final List<String> errors = result.getErrors();
            final StringBuilder message = new StringBuilder("ошибки ассемблирования " + name + ":");
            for (int i = 0; (i < errors.size()) && (i < 5); i++) {
                message.append("\n  ").append(errors.get(i));
            }
            throw new IllegalArgumentException(message.toString());
        }
        return result;
    }
}
