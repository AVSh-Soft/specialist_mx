package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Самопроверка сборки пробника «Синхронизация CPU и ВГ93 при смене частоты»
 * ({@code src/test/resources/tools/freqtst/FREQTST.ASM}) и выгрузка готового
 * {@code FREQTST.COM} для живого прогона в эмуляторе.
 *
 * <p>Проверяются только те свойства, которые проверяемы без запуска: трансляция,
 * адрес загрузки, размер образа, семантика кодов команд и битов статуса и отсутствие
 * мнемоники {@code HLT} в исходнике - опечатка в бите {@code D} или в маске статуса
 * молча обесценивает измерение. Граница семейства TYPE II - маска {@code E0h}: бит
 * {@code D} внутри неё различает одиночную команду и цепочку, но не меняет семейство.
 * Пробник измеряет две оси - режим передачи (по сектору на команду или цепочкой) и способ
 * синхронизации между байтами (строб порта FFF0 либо штатное ожидание «Запроса данных»
 * опросом статуса), поэтому в проверки входит наличие обеих веток: веткой опроса на
 * «Специалисте MX» не пользовалась ни одна принятая программа (она работала на «Орионе»
 * с тактовой 2.5 МГц) и потеряться она могла бы незамеченной.
 * Функциональную часть проверяет живой прогон: стенд без {@code SpecialistMX} её покрыть
 * не может, потому что порт {@code FFF0} держит процессор только когда у контроллера задан
 * {@code fSpMX} (при {@code fSpMX == null} {@code waitDataRequest()} и {@code continueCPU()}
 * ничего не делают), а без HOLD пробник мерил бы не контроллер.</p>
 *
 * @author GigaCode
 */
public final class FreqSyncSelfTest {
    /** Исходник пробника; читается из дерева ресурсов, а не из classpath. */
    private static final Path SOURCE      = Paths.get("src/test/resources/tools/freqtst/FREQTST.ASM");
    /** Куда выгружается собранный бинарь для живого прогона. */
    private static final Path DELIVERABLE = Paths.get(".tmp/FREQTST.COM");

    /** Адрес загрузки .COM: от него считаются все метки исходника. */
    private static final int ORG         = 0x0100;
    /**
     * Верхняя граница образа: транзитная зона CP/M кончается там, где размещён CCP.
     * В этой сборке ступень boot2.2 собирается с {@code ORG 0C000h}, а биос V1.6
     * передаёт управление командным интерпретатором по {@code ccpcmd EQU 0C407h}, то
     * есть страница 0C000h занята им и транзитной программе там быть нельзя.
     */
    private static final int PROGRAM_TOP = 0xC000;
    /** Мнемоника HLT - в этом эмуляторе открывает окно отладчика, в пробнике её быть не может. */
    private static final String HLT      = "HLT";

    /** Бит D (мультирекорд) в командах TYPE II. */
    private static final int BIT_D      = 0b0001_0000;
    /** Бит U (обновить регистр дорожки) в командах TYPE I. */
    private static final int BIT_U      = 0b0001_0000;
    /** Бит h (загрузка головки) в командах TYPE I: без него индексный импульс не виден. */
    private static final int BIT_H      = 0b0000_1000;
    /** Выдержка загрузки головки в команде TYPE II. */
    private static final int BIT_LOAD   = 0b0000_0100;
    /** Сверять сторону из бита 3 команды - в пробнике сторона берётся из порта FFF2. */
    private static final int BIT_CMPSD  = 0b0000_0010;
    /** Маска семейства TYPE II: бит D в неё не входит, цепочка и одиночная команда - одно семейство. */
    private static final int MASK_TYPE2  = 0b1110_0000;
    /** Маска старшей тетрады - по ней контроллер различает TYPE I и TYPE IV. */
    private static final int MASK_NIBBLE = 0b1111_0000;
    /** Чтение записи (TYPE II). */
    private static final int TYPE2_READ  = 0b1000_0000;
    /** Запись записи (TYPE II). */
    private static final int TYPE2_WRITE = 0b1010_0000;
    /** Семейство поиска (TYPE I). */
    private static final int FAM_SEEK  = 0b0001_0000;
    /** Семейство принудительного прерывания (TYPE IV). */
    private static final int FAM_FORCE = 0b1101_0000;
    /**
     * Маска статуса в {@code rdexit} биоса V1.6 ({@code ANI 0DDh}): она снимает
     * «Запрос данных» и «Тип адресной метки / ошибку записи», а потерю данных,
     * КС, «Массив не найден», защиту и «Не готов» оставляет в {@code dskerr}.
     */
    private static final int MASK_BIOS = 0b1101_1101;
    /**
     * Бит «Запрос данных» в регистре статуса: его ждёт ветка штатной синхронизации
     * (режим {@code P}); в режиме {@code C} вместо опроса работает строб порта FFF0.
     */
    private static final int ST_DRQ    = 0b0000_0010;
    /** Код {@code ANI} - по нему в собранном образе находится операнд ожидаемого бита. */
    private static final int OP_ANI    = 0xE6;

    private static int passed = 0;
    private static int failed = 0;

    /**
     * Конструктор не используется: класс запускается методом main.
     */
    private FreqSyncSelfTest() {
        //
    }

    /**
     * Вся последовательность проверок пробника синхронизации: общая для main() и прогона под JUnit.
     *
     * @throws IOException если исходник не читается
     */
    private static void runChecks() throws IOException {
        final String source = Asm8080.readSource(Files.readAllBytes(SOURCE), StandardCharsets.UTF_8, SOURCE.toString());
        final Asm8080.Result result = Asm8080.assemble(source, StandardCharsets.UTF_8);

        check(result.isOk(), "исходник транслируется без ошибок " + result.getErrors());
        if (!result.isOk()) {
            dumpErrors(result.getErrors());
        }
        final byte[] image = result.getImage();
        check((image.length > 0) && (result.getOrigin() == ORG),
              String.format("образ начинается с адреса загрузки %04Xh (факт %04Xh, %d байт)",
                            ORG, result.getOrigin(), image.length));
        check(image.length <= (PROGRAM_TOP - ORG),
              String.format("образ (%d байт) умещается ниже %04Xh", image.length, PROGRAM_TOP));

        final Map<String,Integer> sym = result.getSymbols();
        checkCodeFamilies(sym);
        checkStatusBits(sym);
        checkSyncModes(sym, source, image);
        checkDataLayout(sym, image);
        checkCodeEnd(sym, image);
        checkNoHlt(source);
        checkStrings(source);

        // Проверенный бинарь выгружается для живого прогона: приёмка пробника - прогон
        // в эмуляторе на копии загрузочного образа, смены частоты внутри передачи.
        try {
            Files.createDirectories(DELIVERABLE.getParent());
            Files.write(DELIVERABLE, image);
            System.out.println("FREQTST.COM сохранён: " + DELIVERABLE.toAbsolutePath() + " (" + image.length + " байт)");
        } catch (final IOException e) {
            failed++;
            System.out.println("Не удалось сохранить FREQTST.COM: " + e);
        }

        System.out.printf("passed=%d failed=%d%n", passed, failed);
    }

    /**
     * Точка входа: протокол приёмки в консоль и код возврата для запуска вручную.
     *
     * @param args не используются
     * @throws IOException если исходник не читается
     */
    static void main(final @NotNull String[] args) throws IOException {
        runChecks();
        if (failed > 0) {
            System.exit(1);
        }
    }

    /**
     * Прогон под JUnit: те же проверки, любая неудача даёт AssertionError.
     *
     * @throws IOException если исходник не читается
     */
    @Test
    void selfChecksPass() throws IOException {
        runChecks();
        assertEquals(0, failed);
    }

    /**
     * Коды команд должны давать те семейства и биты, на которые смотрит эмуляция:
     * иначе команда уйдёт не в тот обработчик и прогон измеряет не то.
     */
    private static void checkCodeFamilies(final @NotNull Map<String,Integer> sym) {
        checkFam(sym, "CMD_RD",   TYPE2_READ,  MASK_TYPE2,  "чтение записи - TYPE II без бита записи");
        checkFam(sym, "CMD_RDMU", TYPE2_READ,  MASK_TYPE2,  "чтение цепочкой - то же семейство, что и одиночное");
        checkFam(sym, "CMD_WR",   TYPE2_WRITE, MASK_TYPE2,  "запись записи - TYPE II с битом записи");
        checkFam(sym, "CMD_WRMU", TYPE2_WRITE, MASK_TYPE2,  "запись цепочкой - то же семейство, что и одиночная");
        checkFam(sym, "CMD_SEEK", FAM_SEEK,    MASK_NIBBLE, "поиск - семейство TYPE I");
        checkFam(sym, "CMD_FINT", FAM_FORCE,   MASK_NIBBLE, "принудительное прерывание - TYPE IV");
        checkBit(sym, "CMD_WRMU", BIT_D, true , "у цепочки записи взведён бит D");
        checkBit(sym, "CMD_RDMU", BIT_D, true , "у цепочки чтения взведён бит D");
        checkBit(sym, "CMD_WR"  , BIT_D, false, "одиночная запись подаётся без бита D");
        checkBit(sym, "CMD_RD"  , BIT_D, false, "одиночное чтение подаётся без бита D");
        checkChain(sym, "CMD_RD", "CMD_RDMU");
        checkChain(sym, "CMD_WR", "CMD_WRMU");
        checkBit(sym, "CMD_RD"  , BIT_CMPSD, false, "чтение не сверяет сторону номера сектора - сторона берётся из порта FFF2");
        checkBit(sym, "CMD_WR"  , BIT_CMPSD, false, "запись не сверяет сторону номера сектора - сторона берётся из порта FFF2");
        checkBit(sym, "CMD_WR"  , BIT_LOAD, true , "запись идёт с выдержкой загрузки головки");
        checkBit(sym, "CMD_SEEK", BIT_U, true , "поиск обновляет регистр дорожки (бит U)");
        checkBit(sym, "CMD_SEEK", BIT_H, true , "поиск загружает головку (бит h): без неё индексный импульс не виден");
    }

    /**
     * Биты статуса, которые пробник считает по отдельности, не должны перекрываться:
     * перекрывшийся бит приписал бы счётчик не тому событию.
     */
    private static void checkStatusBits(final @NotNull Map<String,Integer> sym) {
        final String[] names = {"ST_LOST", "ST_CRC", "ST_RNF", "ST_FLT", "ST_PROT", "ST_NRDY"};
        int union = 0;
        boolean distinct = true;
        for (final String name : names) {
            final Integer bit = value(sym, name);
            if ((bit == null) || ((bit & (bit - 1)) != 0)) {
                distinct = false;
            } else if ((union & bit) != 0) {
                distinct = false;
            } else {
                union |= bit;
            }
        }
        check(distinct, "считаемые биты статуса - различные непустые степени двойки");
        // «Прочие» - только те биты, под которые нет отдельного счётчика; LOST, CRC и RNF
        // считаются сами по себе, иначе один статус попал бы в два счётчика сразу.
        final Integer other = value(sym, "ST_OTHER");
        final int    others = orBits(sym, "ST_FLT", "ST_PROT", "ST_NRDY");
        check((other != null) && (other == others), "группа «прочие ошибки» равна сумме её битов");
        final Integer lost = value(sym, "ST_LOST");
        check((lost != null) && ((MASK_BIOS & lost) != 0),
              "бит «Потеря данных» переживает маску биоса 0DDh: CP/M заметит потерю как BAD SECTOR, но не назовёт место");
        final Integer fault = value(sym, "ST_FLT");
        check((fault != null) && ((MASK_BIOS & fault) == 0),
              "маска биоса 0DDh снимает бит типа адресной метки: он ставится по биту 0 команды, а не как ошибка");
        check((MASK_BIOS & ST_DRQ) == 0,
              "маска биоса 0DDh снимает и «Запрос данных»: штатными средствами CP/M этот бит не измерить, отсюда собственный учёт в пробнике");
    }

    /**
     * Пробник меряет два способа синхронизации между байтами: строб порта FFF0
     * (аппаратный HOLD, как в биосе V1.6) и штатное ожидание «Запроса данных» опросом
     * статуса. Ветка опроса - тот путь, которым на «Специалисте MX» не пользовалась ни
     * одна принятая программа (он работал на «Орионе» с тактовой 2.5 МГц), поэтому её
     * обрыв в прогоне не виден: протокол выглядел бы как удачный прогон режима HOLD.
     */
    private static void checkSyncModes(final @NotNull Map<String,Integer> sym,
                                       final @NotNull String source,
                                       final byte @NotNull [] image) {

        check((value(sym, "sync") != null) && (value(sym, "cntdrq") != null),
              "есть ячейка выбранного способа и счётчик таймаутов ожидания DRQ");
        check((value(sym, "bdy") != null) && (value(sym, "wtdrq") != null),
              "ожидание байта вынесено в общий вызов bdy с веткой wtdrq");
        check(hasInstruction(source, "STA", "cpuhold"),
              "ветка HOLD: перед байтом стробится порт ожидания (как phyrd/phywr биоса)");
        check(hasInstruction(source, "LDA", "sync"),
              "перед каждым байтом способ синхронизации читается из ячейки, а не зашит");
        check(countInstructions(source, "CALL", "bdy") == 2,
              "оба цикла передачи - записи и чтения - ждут байт через общий вызов");
        check(countImmediate(image, OP_ANI, ST_DRQ) >= 1,
              "ветка опроса ждёт ровно бит «Запрос данных»: в коде есть ANI 02h");
    }

    /**
     * Размер данных и стека должен оставлять запас: ячейки входят в образ через DS,
     * поэтому растут вместе с файлом, а собственный стек обязан покрывать вызовы BDOS.
     */
    private static void checkDataLayout(final @NotNull Map<String,Integer> sym, final byte @NotNull [] image) {
        final Integer stack = value(sym, "stack");
        final Integer mode  = value(sym, "mode");
        final Integer depth = value(sym, "STACKSZ");
        check((stack != null) && (mode != null) && (depth != null) && (stack > mode)
                      && (stack + depth <= ORG + image.length),
              "ячейки и собственный стек умещаются в образ до его конца");
        final Integer sectors = value(sym, "SECLST");
        final Integer blocks  = value(sym, "BLKSCT");
        check((sectors != null) && (blocks != null) && (sectors * blocks * 256 == 5 * 1024),
              "передача за команду равна 5 секторам по 1024 байта, как в раскладке ODI");
    }

    /**
     * Граница кода нужна, чтобы отличать код от ячеек и строк: она же показывает,
     * сколько места занимают данные (через DS они входят в образ).
     */
    private static void checkCodeEnd(final @NotNull Map<String,Integer> sym, final byte @NotNull [] image) {
        final Integer codeEnd = value(sym, "codeend");
        check((codeEnd != null) && (codeEnd > ORG) && (codeEnd <= ORG + image.length),
              String.format("метка границы кода codeend внутри образа (код %d байт, данных и стека %d)",
                            codeEnd == null ? -1 : codeEnd - ORG,
                            codeEnd == null ? -1 : image.length - (codeEnd - ORG)));
    }

    /**
     * HLT в этом эмуляторе открывает окно отладчика, поэтому в пробнике её быть не
     * должно. Ищется мнемоника в исходнике, а не байт 76h в образе: младший байт
     * адреса попадает в команды LXI/SHLD/XLAT и даёт ложные срабатывания (в собранном
     * образе так выглядит {@code LXI D,t_muOn}).
     */
    private static void checkNoHlt(final @NotNull String source) {
        for (final String line : source.split("\r?\n")) {
            final String mnemonic = firstToken(line);
            if (HLT.equalsIgnoreCase(mnemonic)) {
                check(false, "в исходнике нет HLT (найдена в строке: " + line.trim() + ")");
                return;
            }
        }
        check(true, "в исходнике нет HLT");
    }

    /**
     * Первая мнемоника строки: комментарий и стоящая в начале метка отбрасываются,
     * потому что метка и команда могут стоять на одной строке.
     */
    @NotNull
    private static String firstToken(final @NotNull String line) {
        final String body = codeOf(line);
        final int    end  = body.indexOf(' ');
        return end < 0 ? body : body.substring(0, end);
    }

    /** Часть строки без комментария и без ведущей метки - то, что транслируется в код. */
    @NotNull
    private static String codeOf(final @NotNull String line) {
        final int    comment = line.indexOf(';');
        final String code    = (comment < 0 ? line : line.substring(0, comment)).trim();
        final int    colon   = code.indexOf(':');
        final int    space   = code.indexOf(' ');
        return ((colon >= 0) && ((space < 0) || (colon < space))) ? code.substring(colon + 1).trim() : code;
    }

    /** Встречается ли в коде строка с нужной мнемоникой и нужным первым аргументом. */
    private static boolean hasInstruction(final @NotNull String source, final @NotNull String mnemonic,
                                          final @NotNull String operand) {
        return countInstructions(source, mnemonic, operand) > 0;
    }

    /** Сколько раз в коде встречается строка «mnemonic operand ...» - ловит потерянную ветку. */
    private static int countInstructions(final @NotNull String source, final @NotNull String mnemonic,
                                         final @NotNull String operand) {
        int found = 0;
        for (final String line : source.split("\r?\n")) {
            final String[] parts = codeOf(line).split("\\s+");
            if ((parts.length > 1) && mnemonic.equalsIgnoreCase(parts[0]) && operand.equalsIgnoreCase(parts[1])) {
                found++;
            }
        }
        return found;
    }

    /** Сколько раз в собранном образе встретился однобайтовый код с таким операндом. */
    private static int countImmediate(final byte @NotNull [] image, final int opcode, final int operand) {
        int found = 0;
        for (int i = 0; (i + 1) < image.length; i++) {
            if (((image[i] & 0xFF) == opcode) && ((image[i + 1] & 0xFF) == operand)) {
                found++;
            }
        }
        return found;
    }

    /**
     * Цепочка (мультирекорд) обязана отличаться от одиночной команды ровно битом D:
     * лишняя разница означала бы, что меняется ещё и направление или проверка стороны.
     */
    private static void checkChain(final @NotNull Map<String,Integer> sym, final @NotNull String single,
                                   final @NotNull String chain) {
        final Integer one = value(sym, single);
        final Integer many = value(sym, chain);
        check((one != null) && (many != null) && ((one ^ many) == BIT_D),
              String.format("цепочка %s отличается от %s только битом D (%02Xh ^ %02Xh)",
                            chain, single, many, one));
    }

    /** Сумма (объединение) перечисленных битов; отсутствующее имя обнуляет результат. */
    private static int orBits(final @NotNull Map<String,Integer> sym, final @NotNull String... names) {
        int union = 0;
        for (final String name : names) {
            final Integer bit = value(sym, name);
            if (bit == null) {
                return -1;
            }
            union |= bit;
        }
        return union;
    }

    /**
     * Функция 9 BDOS печатает до '$': строка без terminator вывела бы мусор вместо
     * следующей надписи, а то и зависла бы перебором памяти.
     */
    private static void checkStrings(final @NotNull String source) {
        int total  = 0;
        int broken = 0;
        for (final String line : source.split("\r?\n")) {
            final String text = line.trim();
            if (text.startsWith("t_") && text.contains("DB")) {
                total++;
                if (!text.contains("'$'")) {
                    broken++;
                    System.out.println("  ОШИБКА: строка без terminator '$': " + text);
                }
            }
        }
        check((total > 0) && (broken == 0), String.format("все печатаемые строки (%d) заканчиваются '$'", total));
    }

    private static void checkFam(final @NotNull Map<String,Integer> sym, final @NotNull String name,
                                 final int family, final int mask, final @NotNull String comment) {
        final Integer code = value(sym, name);
        check((code != null) && ((code & mask) == family), String.format("%s: %s=%02Xh", comment, name, code));
    }

    private static void checkBit(final @NotNull Map<String,Integer> sym, final @NotNull String name,
                                 final int bit, final boolean expected, final @NotNull String comment) {
        final Integer code = value(sym, name);
        check((code != null) && (((code & bit) != 0) == expected),
              String.format("%s: %s=%02Xh", comment, name, code));
    }

    private static Integer value(final @NotNull Map<String,Integer> sym, final @NotNull String name) {
        return sym.get(name);
    }

    private static void check(final boolean ok, final @NotNull String comment) {
        if (ok) {
            passed++;
        } else {
            failed++;
        }
        System.out.println((ok ? "  OK   " : "  FAIL ") + comment);
    }

    /**
     * Печатает список ошибок трансляции - отдельным методом, чтобы вызовы оставались
     * короткими.
     */
    private static void dumpErrors(final @NotNull List<String> errors) {
        for (final String error : errors) {
            System.out.println("  ОШИБКА: " + error);
        }
    }
}
