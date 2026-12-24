package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Самопроверка сборки экранного драйвера CP/M «DSP3 v3.15» (наша сборка авторской
 * v3.14) и выгрузка {@code DSP315.COM} для живого прогона в эмуляторе.
 *
 * <p>Драйвер пошёл собственной линией (VT52-правки приняты живым прогоном), поэтому
 * побайтный контроль ведётся против принятого снимка {@code resources/tools/dsp/DSP315.COM}:
 * его делает сам этот класс ключом {@code --snapshot} и только после живой приёмки. С
 * авторским эталоном {@code DSP314.COM} сборка больше не сверяется — расхождение с ним
 * осознанное и большое; из эталона берутся лишь факты, общие для всех версий драйвера
 * (байт таблицы операций по {@code 0D40Fh}).</p>
 *
 * <p>Без снимка побайтные проверки красны с подсказкой ключа: случайная правка не может
 * прятаться за «мы же собираемся менять», а снимок замораживает эталон сверки сознательно.</p>
 *
 * <p>Проверяются также связи, которые молча ломают загрузку: {@code bodyLen} загрузчика
 * обязана равняться размеру тела (переносится ровно {@code bodyLen} байтов), тело в
 * файле должно идти сразу за загрузчиком, а адрес {@code 0D3FDh} выбран так, чтобы
 * интерфейс CP/M встал на {@code 0D400h} — в {@code xpage}, в которую ходит биос.</p>
 *
 * <p>Страница {@code xpage} общая со ступенью загрузчика {@code Cursor}, которая переносится
 * в неё при каждой загрузке CP/M, — поэтому отдельно держатся признаки, по которым загрузчик
 * узнаёт, кто в машине стоит сейчас: вектор опроса клавиатуры {@code 0C812h}, подпись
 * последними байтами тела и байт {@code CALL} в таблице операций по {@code 0D40Fh}. По
 * последнему байту ступень обязана отличаться от драйвера, иначе установка драйвера поверх
 * штатной ступени выдаётся за «драйвер уже активен».</p>
 *
 * <p>Отдельно держатся трамплины окна обмена: проверяется их машинный код и то, что
 * загрузчик не правит байты внутри уже положенных туда команд. Прежний вариант
 * ({@code LDA kor / STA 0FFD0h+3h}) менял {@code MOV C,M} на {@code MOV M,C} по номеру
 * байта — в листинге этого не видно, и любой сдвиг кода молча ломал перенос тела.</p>
 *
 * @author GigaCode
 */
public final class Dsp3SelfTest {

    /**
     * Кодировка исходников — та же, что у ступеней загрузчика и по умолчанию в CLI {@code Asm8080}.
     */
    private static final Charset ASM_CHARSET = Charset.forName("KOI8-R");

    /**
     * Каталог ресурсов с исходниками и эталоном; читается из дерева, а не из classpath.
     */
    private static final Path SOURCE_DIR = Paths.get("src/test/resources/tools/dsp");
    private static final Path BOOT_SOURCE = SOURCE_DIR.resolve("DSP3BOOT.ASM");
    private static final Path BODY_SOURCE = SOURCE_DIR.resolve("DSP3.ASM");

    /**
     * Эталон автора: {@code DSP314.COM} с дисков владельца; источник фактов, общих для версий.
     */
    private static final Path REFERENCE = SOURCE_DIR.resolve("DSP314.COM");
    /**
     * Принятый снимок сборки — единственный эталон побайтных сверок.
     */
    private static final Path ACCEPTED = SOURCE_DIR.resolve("DSP315.COM");
    /**
     * Куда выгружается собранный бинарь для живого прогона.
     */
    private static final Path DELIVERABLE = Paths.get(".tmp/DSP315.COM");

    /**
     * Ключ режима: текущую сборку записать как принятый снимок.
     */
    private static final String SNAPSHOT_KEY = "--snapshot";

    /**
     * Длина загрузчика в эталоне автора. Факт эталонного файла, а не нашей сборки:
     * адресует внутрь эталона байт таблицы операций — общей для версий проверке признака.
     */
    private static final int REFERENCE_BOOT_LENGTH = 303;

    /**
     * Адрес загрузки {@code .COM}: от него считаются метки загрузчика.
     */
    private static final int BOOT_ORG = 0x0100;
    /**
     * Адрес размещения тела в основной странице.
     */
    private static final int BODY_ORG = 0xD3FD;
    /**
     * Страница обмена драйвера с биосом ({@code xpage}): тело стартует тремя байтами
     * до неё, поэтому интерфейс CP/M обязан попасть ровно на {@code 0D400h}.
     */
    private static final int XPAGE = 0xD400;
    /**
     * Верх транзитной зоны CP/M: страница 0C000h занята CCP.
     */
    private static final int PROGRAM_TOP = 0xC000;
    /**
     * Окно обмена страницами: до него телу нельзя дорасти.
     */
    private static final int EXCHANGE_WINDOW = 0xFFC0;

    /**
     * Имя метки интерфейса CP/M в теле драйвера.
     */
    private static final String SYM_INTERFACE = "CPM";
    /**
     * Имя ячейки размера тела в загрузчике.
     */
    private static final String SYM_BODY_SIZE = "bodyLen";
    /**
     * Метка первого байта тела внутри образа загрузчика (тело идёт сразу за ним).
     */
    private static final String SYM_BODY_BEGIN = "bodyBegin";
    /**
     * Метка возврата в CP/M: на неё прыгает трамплин, положенный в {@code 0FFD0h}.
     */
    private static final String SYM_BACK_TO_CPM = "backCpm";

    /**
     * Трамплины окна обмена в том виде, в каком они обязаны лечь в {@code 0FFD0h}:
     * {@code STA pFC / MOV C,M|MOV M,C / STA pFD / RET} и блок возврата-входа.
     * Значение {@code -1} — операнд перехода, он сверяется отдельно по карте символов.
     * Трамплины чтения и записи отличаются ровно одним байтом команды ({@code 4Eh}
     * против {@code 71h}) — тем самым, который прежний загрузчик правил по адресу
     * {@code 0FFD0h+3h}; здесь проверка держит оба шаблона целиком.
     */
    private static final String[] TRAMPOLINE_LABELS = {"trRead", "trWrite", "trBack"};
    private static final int[][] TRAMPOLINE_BYTES = {
            {0x32, 0xFC, 0xFF, 0x4E, 0x32, 0xFD, 0xFF, 0xC9},
            {0x32, 0xFC, 0xFF, 0x71, 0x32, 0xFD, 0xFF, 0xC9},
            {0xAF, 0x32, 0xFD, 0xFF, 0xC3, -1, -1, 0x32, 0xFC, 0xFF, 0xC3, BODY_ORG & 0xFF, BODY_ORG >> 8},
    };
    /**
     * Смещение операнда JMP в блоке возврата: его адрес обязан совпасть с меткой.
     */
    private static final int BACK_JMP_OPERAND = 5;
    /**
     * Признак «хитрого кода»: правка байта внутри команды, уже положенной в окно обмена.
     */
    private static final String PATCH_MARKER = "0FFD0h+";
    /**
     * Ступень загрузчика: псевдокурсор Cursor занимает ту же страницу {@code xpage}.
     */
    private static final Path CURSOR_STAGE = Paths.get("src/test/resources/tools/builder/Cursor.ASM");
    /**
     * Начало интерфейса биоса ({@code LDA 0FFDEh}) — общий признак Cursor и DSP3.
     */
    private static final int[] INTERFACE_PREFIX = {0x3A, 0xDE, 0xFF};
    /**
     * Метка адреса явного признака в загрузчике.
     */
    private static final String SYM_SIG_ORG = "sigOrg";
    /**
     * Метка эталонной строки признака в загрузчике.
     */
    private static final String SYM_SIG_REF = "sigRef";
    /**
     * Имя длины явного признака в загрузчике: она задаёт и адрес признака.
     */
    private static final String SYM_SIG_LEN = "sigLen";
    /**
     * Метка адреса косвенного признака — байта {@code CALL} в таблице операций драйвера.
     */
    private static final String SYM_OLD_DRIVER_CALL = "dsp3xxCall";
    /**
     * Явный признак установленного драйвера — последние байты тела. Загрузчик сверяет их
     * по адресу, посчитанному от длины тела, поэтому правка длины без правки признака
     * делает проверку красной. Та же строка напечатана в отказе ({@code sigRef}), то есть
     * признак служит и именем версии: «Программа DSP315.COM уже активна».
     */
    private static final int[] DRIVER_SIGNATURE = {'D', 'S', 'P', '3', '1', '5'};
    /**
     * Адрес байта таблицы операций, по которому загрузчик узнаёт сборки без подписи
     * (авторская 3.14 и ниже): у драйвера там {@code CALL CUR}, у ступени {@code Cursor} —
     * {@code CNZ cur64} ровно ради этого различия. Значение закреплено меткой загрузчика,
     * сверяется с ней и с байтами обоих модулей.
     */
    private static final int OLD_DRIVER_CALL = 0x0D40F;
    /**
     * Код {@code CALL} — что лежит в таблице операций у DSP3 всех версий.
     */
    private static final int OP_CALL = 0xCD;

    private static int passed = 0;
    private static int failed = 0;

    /**
     * Конструктор не используется: класс запускается методом main.
     */
    private Dsp3SelfTest() {
        //
    }

    /**
     * Вся последовательность проверок драйвера и загрузчика: общая для main() и прогона
     * под JUnit. Ключ {@code --snapshot} переснимает принятый снимок - из JUnit не передаётся.
     *
     * @param args аргументы командной строки (для ключа {@code --snapshot})
     * @throws IOException если исходники не читаются
     */
    private static void runChecks(final String @NotNull [] args) throws IOException {
        final Asm8080.Result boot = assemble(BOOT_SOURCE);
        final Asm8080.Result body = assemble(BODY_SOURCE);
        check(boot.isOk(), "загрузчик транслируется без ошибок " + boot.getErrors());
        check(body.isOk(), "тело транслируется без ошибок " + body.getErrors());
        if (!boot.isOk() || !body.isOk()) {
            dumpErrors(boot.getErrors());
            dumpErrors(body.getErrors());
            return;
        }

        final byte[] bootImage = boot.getImage();
        final byte[] bodyImage = body.getImage();
        check(boot.getOrigin() == BOOT_ORG,
                String.format("загрузчик начинается с адреса загрузки %04Xh (факт %04Xh)", BOOT_ORG, boot.getOrigin()));
        check(body.getOrigin() == BODY_ORG,
                String.format("тело собирается под адрес %04Xh (факт %04Xh)", BODY_ORG, body.getOrigin()));

        final Integer interfaceAddress = symbol(body.getSymbols(), SYM_INTERFACE);
        check((interfaceAddress != null) && (interfaceAddress == XPAGE),
                String.format("интерфейс CP/M (%s) стоит на странице биоса %04Xh (факт %s)",
                        SYM_INTERFACE, XPAGE, hexOrNull(interfaceAddress)));
        check((body.getOrigin() + bodyImage.length) <= EXCHANGE_WINDOW,
                String.format("тело (%d байт) умещается до окна обмена страницами %04Xh",
                        bodyImage.length, EXCHANGE_WINDOW));

        checkLayout(boot, body);
        checkTrampolines(boot);
        checkDriverSignature(boot, bodyImage);

        final byte[] composite = concat(bootImage, bodyImage);
        check(composite.length <= (PROGRAM_TOP - BOOT_ORG),
                String.format("образ (%d байт) умещается в транзитной зоне ниже %04Xh", composite.length, PROGRAM_TOP));
        checkNoDialectForms();
        checkNoTrampolinePatch();
        checkBodyMatchesAccepted(bodyImage);
        checkAccepted(composite);

        Files.createDirectories(DELIVERABLE.getParent());
        Files.write(DELIVERABLE, composite);
        System.out.println(DELIVERABLE.getFileName() + " сохранён: " + DELIVERABLE.toAbsolutePath()
                + " (" + composite.length + " байт)");
        if (hasSnapshotKey(args)) {
            saveSnapshot(composite);
        }
    }

    /**
     * Точка входа: протокол приёмки в консоль и код возврата для запуска вручную.
     *
     * @param args аргументы командной строки (для ключа {@code --snapshot})
     * @throws IOException если исходники не читаются
     */
    public static void main(final @NotNull String[] args) throws IOException {
        runChecks(args);
        finish();
    }

    /**
     * Прогон под JUnit: те же проверки, любая неудача даёт AssertionError.
     * Без принятого снимка обе побайтные сверки красны - как и в ручном прогоне.
     *
     * @throws IOException если исходники не читаются
     */
    @Test
    void selfChecksPass() throws IOException {
        runChecks(new String[0]);
        assertEquals(0, failed);
    }

    /**
     * Проверяет связи загрузчика с телом: размер переносимого тела и его положение
     * в файле. Обе связи нарушаются молча — загрузка обрывается или стартует мусор.
     */
    private static void checkLayout(final @NotNull Asm8080.Result boot, final @NotNull Asm8080.Result body) {
        final byte[] bootImage = boot.getImage();
        final byte[] bodyImage = body.getImage();
        final Integer declaredSize = symbol(boot.getSymbols(), SYM_BODY_SIZE);
        check((declaredSize != null) && (declaredSize == bodyImage.length),
                String.format("%s загрузчика равна фактическому размеру тела (%d) - переносится ровно столько байтов",
                        SYM_BODY_SIZE, bodyImage.length));

        final Integer bodyBegin = symbol(boot.getSymbols(), SYM_BODY_BEGIN);
        check((bodyBegin != null) && (bodyBegin == BOOT_ORG + bootImage.length),
                String.format("в файле тело идёт сразу за загрузчиком: %s=%s, конец загрузчика=%04Xh",
                        SYM_BODY_BEGIN, hexOrNull(bodyBegin), BOOT_ORG + bootImage.length));
    }

    /**
     * Сверяет машинный код трамплинов окна обмена и переход блока возврата: это
     * единственное, что загрузчик передаёт чужой странице, и переименование меток их
     * менять не должно. Проверка байтов, а не текстовая, потому что ложный трамплин
     * наружу не проявляется - тело просто не дописывается до конца.
     */
    private static void checkTrampolines(final @NotNull Asm8080.Result boot) {
        final byte[] image = boot.getImage();
        final Map<String, Integer> symbols = boot.getSymbols();
        for (int i = 0; i < TRAMPOLINE_LABELS.length; i++) {
            final String label = TRAMPOLINE_LABELS[i];
            final int[] expected = TRAMPOLINE_BYTES[i];
            final Integer at = symbol(symbols, label);
            if (at == null) {
                check(false, "трамплин " + label + " присутствует в загрузчике");
                continue;
            }
            final int start = at - BOOT_ORG;
            if (start < 0 || (start + expected.length) > image.length) {
                check(false, "трамплин " + label + " умещается в образ загрузчика");
                continue;
            }
            final int bad = firstTemplateDifference(image, start, expected);
            check(bad < 0, String.format("трамплин %s собирается как %d байт кода окна обмена%s", label,
                    expected.length, describeTemplate(image, start, expected, bad)));
        }

        final Integer back = symbol(symbols, SYM_BACK_TO_CPM);
        final Integer trampoline = symbol(symbols, TRAMPOLINE_LABELS[TRAMPOLINE_LABELS.length - 1]);
        boolean jumpOk = false;
        if ((back != null) && (trampoline != null)) {
            final int operand = trampoline - BOOT_ORG + BACK_JMP_OPERAND;
            if ((operand >= 0) && (operand + 1 < image.length)) {
                jumpOk = ((image[operand] & 0xFF) + ((image[operand + 1] & 0xFF) << 8)) == back;
            }
        }
        check(jumpOk, String.format("блок возврата прыгает в %s (факт %s) - трамплин из окна обмена ведёт туда",
                SYM_BACK_TO_CPM, hexOrNull(back)));
    }

    /**
     * Смещение первого байта шаблона, не совпавшего с ожидаемым кодом, или -1.
     * Ожидаемое значение {@code -1} означает операнд перехода - он не сверяется.
     */
    private static int firstTemplateDifference(final byte @NotNull [] image, final int start,
                                               final int @NotNull [] expected) {
        for (int k = 0; k < expected.length; k++) {
            if ((expected[k] >= 0) && ((image[start + k] & 0xFF) != expected[k])) {
                return k;
            }
        }
        return -1;
    }

    /**
     * Хвост сообщения о сборке шаблона: что не совпало, если не совпало.
     */
    private static @NotNull String describeTemplate(final byte @NotNull [] image, final int start,
                                                    final int @NotNull [] expected, final int difference) {
        if (difference < 0) {
            return "";
        }
        return String.format("; отличие в байте %d: собрано %02Xh, ожидаем %02Xh",
                difference, image[start + difference] & 0xFF, expected[difference]);
    }

    /**
     * «Хитрый код» в загрузчике запрещён конструктивно: запись байта внутрь команды,
     * уже положенной в окно обмена, не видна ни в листинге, ни в отладчике и ломается
     * молча при любом сдвиге. Вместо неё в исходнике - отдельные шаблоны трамплинов.
     */
    private static void checkNoTrampolinePatch() throws IOException {
        final List<String> lines = Files.readAllLines(BOOT_SOURCE, ASM_CHARSET);
        int bad = 0;
        for (final String line : lines) {
            if (codeOf(line).contains(PATCH_MARKER)) {
                bad++;
                System.out.println("  ОШИБКА: правка байта внутри команды окна обмена: " + line.trim());
            }
        }
        check(bad == 0, "загрузчик не правит байты внутри команд окна обмена");
    }

    /**
     * Склеенные исходники должны оставаться диалекно чистыми: ассемблер RAMFOS допускал
     * локальные метки {@code @@n}, признак конца файла {@code Ъ} и включения вида
     * {@code #имя#}. Иначе склейка перестаёт быть простым конкатенированием.
     */
    private static void checkNoDialectForms() throws IOException {
        for (final Path source : new Path[]{BOOT_SOURCE, BODY_SOURCE}) {
            final List<String> lines = Files.readAllLines(source, ASM_CHARSET);
            int bad = 0;
            for (final String line : lines) {
                final String text = codeOf(line);
                if (text.contains("@@") || text.contains("Ъ") || (text.startsWith("#") && text.endsWith("#"))) {
                    bad++;
                    System.out.println("  ОШИБКА: форма оригинала в склеенном исходнике " + source + ": " + text);
                }
            }
            check(bad == 0, source.getFileName() + ": свободен от форм оригинала (@@, Ъ, #имя#)");
        }
    }

    /**
     * Часть строки до комментария: диалектные формы оригинала помянуты в шапках исходников,
     * а проверке подлежит только код.
     */
    private static @NotNull String codeOf(final @NotNull String line) {
        final int comment = line.indexOf(';');
        return ((comment < 0) ? line : line.substring(0, comment)).trim();
    }

    /**
     * Сверяет сборку с принятым снимком — единственным эталоном побайтного контроля:
     * расхождение с авторской {@code DSP314.COM} стало осознанным и большим, сравнивать
     * с ней сборку больше не с чем. Снимок делает этот же класс ключом {@code --snapshot}
     * после живой приёмки.
     */
    private static void checkAccepted(final byte @NotNull [] composite) throws IOException {
        final byte[] accepted = acceptedSnapshot();
        if (accepted == null) {
            return;
        }
        check(accepted.length == composite.length,
                String.format("длина сборки равна длине принятого снимка: %d байтов (факт %d)",
                        accepted.length, composite.length));
        final int difference = firstDifference(composite, accepted);
        check(difference < 0, String.format("сборка побайтно совпадает с принятым снимком (%s)%s",
                ACCEPTED, (difference < 0) ? ""
                        : "; " + describeDifference(composite, accepted, difference)));
    }

    /**
     * Принятый снимок побайтных сверок. Его отсутствие — красная проверка с подсказкой
     * ключа: без снимка контролю не за что держаться; {@code null} означает, что проверка
     * уже напечатана и вызывающему остаётся выйти.
     */
    private static byte[] acceptedSnapshot() throws IOException {
        if (!Files.exists(ACCEPTED)) {
            check(false, String.format("принятого снимка нет (%s); после живой приёмки снять его ключом %s",
                    ACCEPTED, SNAPSHOT_KEY));
            return null;
        }
        return Files.readAllBytes(ACCEPTED);
    }

    /**
     * Записывает текущую сборку как принятый снимок. Вызывается только по явному ключу:
     * снимок замораживает эталон сверки, и делать это молча нельзя.
     */
    private static void saveSnapshot(final byte @NotNull [] composite) {
        try {
            Files.createDirectories(ACCEPTED.getParent());
            Files.write(ACCEPTED, composite);
            System.out.println("Принятый снимок записан: " + ACCEPTED.toAbsolutePath() + " (" + composite.length + " байт)");
        } catch (final IOException e) {
            failed++;
            System.out.println("Не удалось записать принятый снимок: " + e);
        }
    }

    /**
     * Сверяет тело драйвера отдельным срезом принятого снимка. Загрузчик вправе расти,
     * а тело обязано меняться только там, где правили: отдельная красная отделяет правку
     * тела от правки загрузчика, когда обе сверки красные. Тело в снимке стоит хвостом
     * файла, поэтому срез берётся от конца: рост загрузчика между снимком и текущей
     * сборкой сдвиг тела не маскирует.
     */
    private static void checkBodyMatchesAccepted(final byte @NotNull [] bodyImage) throws IOException {
        final byte[] accepted = acceptedSnapshot();
        if (accepted == null) {
            return;
        }
        if (accepted.length < bodyImage.length) {
            check(false, String.format("в принятом снимке хватает места для тела целиком: %d против %d байтов",
                    accepted.length, bodyImage.length));
            return;
        }
        final byte[] acceptedBody = new byte[bodyImage.length];
        System.arraycopy(accepted, accepted.length - bodyImage.length, acceptedBody, 0, bodyImage.length);
        final int difference = firstDifference(bodyImage, acceptedBody);
        check(difference < 0, String.format("тело драйвера (%d байт) побайтно совпадает с принятым снимком%s",
                bodyImage.length, (difference < 0) ? ""
                        : "; " + describeDifference(bodyImage, acceptedBody, difference)));
    }

    /**
     * Проверка признаков, которыми загрузчик отличает свой драйвер от других обитателей
     * страницы {@code xpage}. Порядок опросов в загрузчике: вектор опроса клавиатуры
     * {@code 0C812h} (в свою страницу его подменяли только самые старые {@code DSP.COM}),
     * затем явная подпись последними байтами тела, и лишь потом — байт {@code CALL}
     * в таблице операций по {@code 0D40Fh}.
     *
     * <p>Интерфейс биоса у Cursor и DSP3 начинается с {@code LDA 0FFDEh}, а ступень boot2.1
     * кладёт Cursor в ту же страницу, куда встаёт тело драйвера, — различают модули байт
     * таблицы операций: у драйвера там {@code CALL}, у ступени — {@code CNZ} с тем же
     * переходом (условие при коде операции 3 заведомо выполнено, работа не меняется).
     * Совпадение этих байтов возвращает прежний дефект: загрузчик принимает Cursor за
     * установленный DSP3 и отказывается ставиться поверх штатной ступени.</p>
     *
     * <p>Адрес подписи загрузчик считает от длины тела, поэтому длина, подпись и адрес
     * проверяются вместе: правка одного без остального делает проверку красной.</p>
     */
    private static void checkDriverSignature(final @NotNull Asm8080.Result boot, final byte @NotNull [] bodyImage) throws IOException {
        final int entry = XPAGE - BODY_ORG;
        check((bodyImage.length > (entry + INTERFACE_PREFIX.length)) && prefixMatches(bodyImage, entry, INTERFACE_PREFIX),
                String.format("интерфейс тела (%04Xh) начинается с LDA 0FFDEh", XPAGE));

        final int sigTail = bodyImage.length - DRIVER_SIGNATURE.length;
        check(prefixMatches(bodyImage, sigTail, DRIVER_SIGNATURE),
                "тело кончается явным признаком " + signatureText() + " — им загрузчик узнаёт свой драйвер");
        final Integer sigOrg = symbol(boot.getSymbols(), SYM_SIG_ORG);
        check((sigOrg != null) && (sigOrg == BODY_ORG + sigTail),
                String.format("адрес признака в загрузчике (%s) совпал с концом тела (%04Xh)",
                        hexOrNull(sigOrg), BODY_ORG + sigTail));
        final Integer sigRef = symbol(boot.getSymbols(), SYM_SIG_REF);
        check((sigRef != null) && prefixMatches(boot.getImage(), sigRef - BOOT_ORG, DRIVER_SIGNATURE),
                "эталонная строка признака в загрузчике совпадает с подписью тела");
        final Integer sigLen = symbol(boot.getSymbols(), SYM_SIG_LEN);
        check((sigLen != null) && (sigLen == DRIVER_SIGNATURE.length),
                String.format("длина признака в загрузчике (%s) равна длине подписи сборки (%d)",
                        (sigLen == null) ? "нет метки" : sigLen.toString(), DRIVER_SIGNATURE.length));

        final boolean isJump = (bodyImage.length > 2) && ((bodyImage[0] & 0xFF) == 0xC3);
        final int target = isJump ? ((bodyImage[1] & 0xFF) | ((bodyImage[2] & 0xFF) << 8)) : -1;
        check(isJump && (target >= XPAGE) && (target < EXCHANGE_WINDOW),
                String.format("тело начинается с вектора JMP внутрь страницы — на %04Xh прыгает трамплин инициализации (факт %s)",
                        BODY_ORG, isJump ? String.format("%04Xh", target) : "не JMP"));

        checkOperationTableCall(boot, bodyImage);

        final Asm8080.Result cursor = assemble(CURSOR_STAGE);
        check(cursor.isOk(), "ступень Cursor транслируется без ошибок " + cursor.getErrors());
        if (!cursor.isOk()) {
            return;
        }
        final byte[] stage = cursor.getImage();
        check((cursor.getOrigin() == XPAGE) && prefixMatches(stage, 0, INTERFACE_PREFIX),
                String.format("Cursor собирается на %04Xh с тем же интерфейсом биоса — страницу он занимает общую с DSP3", XPAGE));
        final int cursorByte = byteAt(stage, OLD_DRIVER_CALL - XPAGE);
        check((cursorByte >= 0) && (cursorByte != OP_CALL),
                String.format("у Cursor в таблице операций (%04Xh) не %02Xh (факт %s) — иначе загрузчик примет ступень за установленный DSP3",
                        OLD_DRIVER_CALL, OP_CALL, hexOrDash(cursorByte)));
    }

    /**
     * Косвенный признак сборок без подписи: байт {@code CALL} в таблице операций по
     * {@code 0D40Fh}. Проверяются адрес из загрузчика, байт нашей сборки и байт авторского
     * эталона — по этому байту загрузчик узнаёт и авторскую 3.14, поэтому признак не должен
     * зависеть от того, чья сборка стоит в машине.
     */
    private static void checkOperationTableCall(final @NotNull Asm8080.Result boot, final byte @NotNull [] bodyImage) throws IOException {
        final Integer callAddress = symbol(boot.getSymbols(), SYM_OLD_DRIVER_CALL);
        check((callAddress != null) && (callAddress == OLD_DRIVER_CALL),
                String.format("адрес косвенного признака в загрузчике (%s) равен %04Xh — байту таблицы операций драйвера",
                        hexOrNull(callAddress), OLD_DRIVER_CALL));

        final int bodyByte = byteAt(bodyImage, OLD_DRIVER_CALL - BODY_ORG);
        check(bodyByte == OP_CALL,
                String.format("в таблице операций собранного тела (%04Xh) лежит CALL (факт %s)",
                        OLD_DRIVER_CALL, hexOrDash(bodyByte)));

        final byte[] reference = Files.readAllBytes(REFERENCE);
        final int referenceByte = byteAt(reference, REFERENCE_BOOT_LENGTH + OLD_DRIVER_CALL - BODY_ORG);
        check(referenceByte == OP_CALL,
                String.format("в таблице операций авторского эталона %s тот же CALL (факт %s) — признак общий для версий",
                        REFERENCE.getFileName(), hexOrDash(referenceByte)));
    }

    /**
     * Байт образа по смещению или {@code -1}, если смещения нет: проверки байтов-признаков
     * не должны падать индексом, когда тело или эталон укоротились.
     */
    private static int byteAt(final byte @NotNull [] image, final int offset) {
        return ((offset < 0) || (offset >= image.length)) ? -1 : (image[offset] & 0xFF);
    }

    /**
     * Байт как hex для сообщения; {@code -1} — «байта нет».
     */
    private static @NotNull String hexOrDash(final int value) {
        return (value < 0) ? "байта нет" : String.format("%02Xh", value);
    }

    /**
     * Признак установленного драйвера как текст — для сообщений самопроверки.
     */
    private static @NotNull String signatureText() {
        final StringBuilder text = new StringBuilder(DRIVER_SIGNATURE.length + 2);
        text.append('\'');
        for (final int symbol : DRIVER_SIGNATURE) {
            text.append((char) symbol);
        }
        return text.append('\'').toString();
    }

    /**
     * Сверяет байты образа с шаблоном: значение {@code -1} в шаблоне — любой байт.
     */
    private static boolean prefixMatches(final byte @NotNull [] image, final int offset, final int @NotNull [] pattern) {
        if ((offset < 0) || ((offset + pattern.length) > image.length)) {
            return false;
        }
        for (int i = 0; i < pattern.length; i++) {
            if ((pattern[i] >= 0) && ((image[offset + i] & 0xFF) != pattern[i])) {
                return false;
            }
        }
        return true;
    }

    /**
     * Транслирует исходник из каталога ресурсов.
     */
    private static Asm8080.Result assemble(final @NotNull Path source) throws IOException {
        final String text = Asm8080.readSource(Files.readAllBytes(source), ASM_CHARSET, source.toString());
        return Asm8080.assemble(text, ASM_CHARSET);
    }

    /**
     * Ищет метку по имени: сначала точно, затем без учёта регистра - имена в исходниках
     * правятся, а смысл проверки от этого не меняется.
     */
    private static Integer symbol(final @NotNull Map<String, Integer> symbols, final @NotNull String name) {
        final Integer exact = symbols.get(name);
        if (exact != null) {
            return exact;
        }
        for (final Map.Entry<String, Integer> entry : symbols.entrySet()) {
            if (name.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * Смещение первого различающегося байта или -1, если общий префикс совпадает
     * целиком: хвост более длинного массива различием не считается.
     */
    private static int firstDifference(final byte @NotNull [] image, final byte @NotNull [] other) {
        final int common = Math.min(image.length, other.length);
        for (int i = 0; i < common; i++) {
            if (image[i] != other[i]) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Человекочитаемое описание расхождения: сколько байтов совпало, где первое
     * отличие и чем отличаются длины.
     */
    private static @NotNull String describeDifference(final byte @NotNull [] image, final byte @NotNull [] other,
                                                      final int difference) {
        if (difference < 0) {
            return String.format("совпадает на %d байта(ов), длины %d/%d",
                    Math.min(image.length, other.length), image.length, other.length);
        }
        return String.format("совпало %d байта(ов), первое отличие в %04Xh: собрано %02Xh, ожидаем %02Xh; длины %d/%d",
                difference, difference, image[difference] & 0xFF, other[difference] & 0xFF,
                image.length, other.length);
    }

    private static byte @NotNull [] concat(final byte @NotNull [] first, final byte @NotNull [] second) {
        final byte[] result = new byte[first.length + second.length];
        System.arraycopy(first, 0, result, 0, first.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    private static boolean hasSnapshotKey(final @NotNull String[] args) {
        for (final String arg : args) {
            if (SNAPSHOT_KEY.equals(arg)) {
                return true;
            }
        }
        return false;
    }

    private static @NotNull String hexOrNull(final Integer value) {
        return (value == null) ? "нет метки" : String.format("%04Xh", value);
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

    /**
     * Итог прогона и код возврата: самопроверка запускается как шаг сборки.
     */
    private static void finish() {
        System.out.printf("passed=%d failed=%d%n", passed, failed);
        if (failed > 0) {
            System.exit(1);
        }
        System.exit(0);
    }
}
