package ru.avsh.specialist.mx.cpm;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * Проверка дозаписи файлов с ПК в существующий образ «Специалиста MX» —
 * то, что делает пункт меню «Добавить файлы в образ CP/M…».
 *
 * <p>Сценарии идут на реальной копии образа {@code CPM_TurboPascalZ80.odi}: синтетический
 * образ проверяет только арифметику блоков, а здесь важно, что дозапись не портит каталог
 * и системные дорожки настоящего диска.
 *
 * <p>Проверяется: дозапись нового файла, режим «заменить» (файл не дублируется), режим
 * «дописать копию» (появляется {@code NAME~1.EXT}), и то, что при ошибке (переполнение диска)
 * байты образа на диске остаются прежними.
 *
 * @author -=AVSh=-
 */
public final class CpmAppendSelfTest {
    /** Каталог эталонных образов. */
    private static final String RESOURCE_DIR = "src/test/resources/cpm";
    /** Образ «Специалиста MX» с загрузчиком на четырёх системных дорожках. */
    private static final String SAMPLE_IMAGE = "CPM_TurboPascalZ80.odi";
    /** Размер записи каталога CP/M. */
    private static final int DIR_ENTRY_SIZE = 32;
    /**
     * Смещение каталога в файле эталонного образа: четыре системные дорожки
     * (4 × 2 × 5 × 1024 = 40960 байт) делятся между загрузчиком и каталогом пополам.
     */
    private static final int DIR_FILE_OFFSET = 20480;
    /**
     * Номера записей каталога, которые освобождаются, чтобы появилось место под дозапись.
     *
     * <p>Эталонный образ заполнен почти под завязку: в каталоге живых записей — 0…36, а записи
     * 40 и 41 это уже удалённые {@code $$$.SUB}. Последняя живая запись на диске — 39-я;
     * освобождая именно её, следующий файл кладётся за пределы живого каталога, то есть
     * дозапись ищет место в хвосте, где записи уже помечены {@code 0xE5}.
     */
    private static final int LAST_LIVE_SLOT = 39;

    /**
     * Вся последовательность сценариев дозаписи: общая для main() и прогона под JUnit.
     *
     * @throws Exception если проверка не прошла
     */
    private static void runAll() throws Exception {
        final Path tempDir = Files.createTempDirectory("spmx_cpm_append_");
        int passed = 0;
        try {
            checkAppendNewFile       (tempDir); passed++;
            checkReplaceExistingFile (tempDir); passed++;
            checkKeepCopyWithSuffix  (tempDir); passed++;
            checkDiskFullKeepsImage  (tempDir); passed++;
            checkAppendableChecks    (tempDir); passed++;
            checkContainsHostFiles   (tempDir); passed++;
            checkAppendAfterDeleted  (tempDir); passed++;
            checkCopyOfDeletedFile   (tempDir); passed++;
            checkNonCpmDiskRejected  (tempDir); passed++;
            checkLoaderPair          (tempDir); passed++;
            checkEmptyImageAccepted  (tempDir); passed++;
            checkRussianNameTranslit (tempDir); passed++;
            checkHoleInDirectoryFilled(tempDir); passed++;
            checkFreedBlocksReused   (tempDir); passed++;
        } finally {
            deleteRecursively(tempDir);
        }
        System.out.printf("CpmAppendSelfTest: OK (passed=%d failed=0)%n", passed);
    }

    /**
     * Точка входа: тот же прогон, что и прежде.
     *
     * @param args аргументы командной строки (не используются)
     * @throws Exception если проверка не прошла
     */
    static void main(final String[] args) throws Exception {
        runAll();
    }

    /**
     * Прогон под JUnit: неудача любого сценария даёт AssertionError.
     *
     * @throws Exception если проверка не прошла
     */
    @Test
    void selfChecksPass() throws Exception {
        runAll();
    }

    /**
     * Новый файл дозаписывается в образ и читается обратно.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkAppendNewFile(final Path tempDir) throws Exception {
        final File image   = copySample(tempDir, "new");
        final File host    = writeHostFile(tempDir, "hello.txt", "Hello, CP/M!");
        final int  before  = readFileNames(image).size();

        final CpmImageWriter writer = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        final boolean conflict = writer.listFileNames(0).contains("HELLO.TXT");
        if (conflict) {
            throw new AssertionError("[new] HELLO.TXT не должен конфликтовать");
        }
        writer.writeHostFiles(List.of(host), 0, false);
        writer.saveTo(image);

        final List<CpmImageReader.CpmFile> after = readFiles(image);
        if (after.size() != before + 1) {
            throw new AssertionError(String.format(
                    "[new] файлов стало %d вместо %d", after.size(), before + 1));
        }
        final CpmImageReader.CpmFile hello = findFile(after, "HELLO.TXT");
        if (!"Hello, CP/M!".equals(dataToString(hello))) {
            throw new AssertionError("[new] тело HELLO.TXT прочитано неверно");
        }
        if (writer.getUsedDirEntries() <= before) {
            throw new AssertionError("[new] число занятых записей каталога не выросло");
        }
        if (!DiskProfile.SPECIALIST_MX.getName()
                .equals(DiskProfileFactory.detect(image).getName())) {
            throw new AssertionError("[new] образ после дозаписи не опознан");
        }

        // Пустой файл (0 байт) должен записываться с rc=0 и читаться обратно как пустой массив
        final File emptyHost = writeHostFile(tempDir, "empty.txt", "");
        final CpmImageWriter emptyWriter = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        emptyWriter.writeHostFiles(List.of(emptyHost), 0, false);
        if (!CpmImageWriter.containsHostFiles(
                List.of(emptyHost),
                CpmImageReader.readAllFiles(emptyWriter.getImageData(), DiskProfile.SPECIALIST_MX),
                false)) {
            throw new AssertionError("[new] пустой файл EMPTY.TXT не прошёл сверку каталога");
        }
        emptyWriter.saveTo(image);

        final CpmImageReader.CpmFile emptyRead = findFile(readFiles(image), "EMPTY.TXT");
        if (emptyRead.getData().length != 0) {
            throw new AssertionError("[new] длина пустого файла EMPTY.TXT должна быть 0 байт");
        }
    }

    /**
     * При замене имя не дублируется: у заменённого файла ровно один экстент.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkReplaceExistingFile(final Path tempDir) throws Exception {
        final File image  = copySample(tempDir, "replace");
        final File host   = writeHostFile(tempDir, "TURBO.COM", "replaced body");
        final int  before = readFiles(image).size();

        final CpmImageWriter writer = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        if (!writer.listFileNames(0).contains("TURBO.COM")) {
            throw new AssertionError("[replace] TURBO.COM не найден во входном образе");
        }
        writer.writeHostFiles(List.of(host), 0, true);
        writer.saveTo(image);

        final List<CpmImageReader.CpmFile> after = readFiles(image);
        if (after.size() != before) {
            throw new AssertionError(String.format(
                    "[replace] после замены файлов %d вместо %d", after.size(), before));
        }
        final CpmImageReader.CpmFile turbo = findFile(after, "TURBO.COM");
        if (!"replaced body".equals(dataToString(turbo))) {
            throw new AssertionError("[replace] тело TURBO.COM не заменилось");
        }
    }

    /**
     * Режим «дописать копию» добавляет файл с суффиксом {@code ~1}, исходный остаётся.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkKeepCopyWithSuffix(final Path tempDir) throws Exception {
        final File image  = copySample(tempDir, "suffix");
        final File host   = writeHostFile(tempDir, "TURBO.COM", "copy body");
        final int  before = readFiles(image).size();

        final CpmImageWriter writer = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        writer.writeHostFiles(List.of(host), 0, false);
        writer.saveTo(image);

        final List<CpmImageReader.CpmFile> after = readFiles(image);
        if (after.size() != before + 1) {
            throw new AssertionError(String.format(
                    "[suffix] файлов стало %d вместо %d (копия должна быть только одна)",
                    after.size(), before + 1));
        }
        if (!writer.listFileNames(0).contains("TURBO~1.COM")) {
            throw new AssertionError("[suffix] копия TURBO~1.COM не появилась в каталоге");
        }
        if (findFile(after, "TURBO~1.COM") == null) {
            throw new AssertionError("[suffix] TURBO~1.COM не читается из образа");
        }
    }

    /**
     * Переполнение диска: {@link CpmImageWriter#saveTo(File)} не вызывается и байты образа
     * на диске остаются прежними.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkDiskFullKeepsImage(final Path tempDir) throws Exception {
        final File image  = copySample(tempDir, "full");
        final byte[] before = Files.readAllBytes(image.toPath());

        final List<File> hosts = new ArrayList<>();
        final Path   bigDir    = tempDir.resolve("full_host");
        Files.createDirectories(bigDir);
        for (int i = 0; i < 40; i++) {
            final Path p = bigDir.resolve(String.format("BIG%02d.BIN", i));
            final byte[] body = new byte[32 * 1024];
            Arrays.fill(body, (byte) ('A' + (i % 26)));
            Files.write(p, body);
            hosts.add(p.toFile());
        }

        final CpmImageWriter writer = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        boolean thrown = false;
        try {
            writer.writeHostFiles(hosts, 0, false);
            writer.saveTo(image);
        } catch (IOException _) {
            thrown = true;
        }
        if (!thrown) {
            throw new AssertionError("[full] переполнение диска не замечено");
        }

        final byte[] after = Files.readAllBytes(image.toPath());
        if (!Arrays.equals(before, after)) {
            throw new AssertionError("[full] образ на диске изменился после ошибки записи");
        }
    }

    /**
     * {@link CpmImageWriter#checkAppendable(File, DiskProfile)}: принимает образ «Специалиста MX»
     * с четырьмя системными дорожками и отклоняет не тот размер, не тот профиль и отсутствие файла.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkAppendableChecks(final Path tempDir) throws Exception {
        final File good = copySample(tempDir, "check");
        if (CpmImageWriter.checkAppendable(good, DiskProfile.SPECIALIST_MX) != null) {
            throw new AssertionError("[check] образ «Специалиста MX» отклонён");
        }
        // Тот же размер, другая раскладка: каталог стоит по другому смещению, и файлов
        // по профилю «четыре системные дорожки» не читается. Двухдорожечной раскладки
        // в конвертере нет — она не подтверждена ни одним образом, поэтому «чужая»
        // раскладка здесь описана прямо.
        final DiskProfile foreign = new DiskProfile(
                "чужая раскладка (3 sys tracks)", 80, 2, 5, 1024, 3, 2048, 128, null);
        if (CpmImageWriter.checkAppendable(good, foreign) == null) {
            throw new AssertionError("[check] принят образ чужой раскладки того же размера");
        }

        final Path small = tempDir.resolve("small.odi");
        Files.write(small, new byte[1024]);
        if (CpmImageWriter.checkAppendable(small.toFile(), DiskProfile.SPECIALIST_MX) == null) {
            throw new AssertionError("[check] принят образ неверного размера");
        }

        final File absent = tempDir.resolve("absent.odi").toFile();
        if (CpmImageWriter.checkAppendable(absent, DiskProfile.SPECIALIST_MX) == null) {
            throw new AssertionError("[check] принят несуществующий файл");
        }
    }

    /**
     * {@code .odi} — это посекторный дамп, и под ним лежит не только CP/M.
     *
     * <p>Синтетический образ повторяет настоящие диски другой ОС для «Специалиста MX»
     * ({@code bst_mx.odi}, {@code LafanG1.odi}): та же геометрия 800 КБ и четыре системные
     * дорожки, но каталог на 20480 — свой, с байтами {@code D3}/{@code 8B} на месте кода
     * пользователя и имени. Разобранный по правилам CP/M, он даёт файлы с пустыми именами
     * и данными из чужой файловой системы, поэтому конвертер обязан такой диск отвергнуть —
     * и при открытии, и при проверке перед дозаписью.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkNonCpmDiskRejected(final Path tempDir) throws Exception {
        final byte[] image = new byte[DiskProfile.SPECIALIST_MX.getImageSize()];
        Arrays.fill(image, (byte) 0x03);
        for (int off = 0; off < 4 * 2 * 5 * 1024; off += 32) {
            image[off]      = (byte) 0x8B;
            image[off + 15] = (byte) 0xFF;
            for (int c = 1; c <= 12; c++) {
                image[off + c] = (byte) 0xD3;
            }
        }
        // Пара загрузчика валидна: проверяется именно отказ по каталогу, а не по паре.
        image[0x13FE] = (byte) 0x74;
        image[0x13FF] = (byte) 0x75;
        final File ramfos = tempDir.resolve("ramfos_like.odi").toFile();
        Files.write(ramfos.toPath(), image);

        if (rejects(ramfos) == null) {
            throw new AssertionError("[non-cpm] диск без каталога CP/M показан доступным конвертеру");
        }
        try {
            DiskProfileFactory.readAllFiles(ramfos);
            throw new AssertionError("[non-cpm] диск без каталога CP/M прочитан как CP/M");
        } catch (final IOException expected) {
            if (!expected.getMessage().contains("каталога CP/M")) {
                throw new AssertionError("[non-cpm] неожиданная причина отказа: " + expected.getMessage());
            }
        }
        if (CpmImageWriter.checkAppendable(ramfos, DiskProfile.SPECIALIST_MX) == null) {
            throw new AssertionError("[non-cpm] диск без каталога CP/M принят для дозаписи");
        }
    }

    /**
     * Проверяет пару байтов загрузчика: ПЗУ «Специалиста MX» запускает диск только тогда, когда
     * второй байт пары равен первому плюс единица.
     *
     * <p>Значения проверены на живом эмуляторе: подмена пары в {@code CPM_TurboPascalZ80.odi}
     * на {@code 0x36 0x38} и на {@code 0x00 0x00} даёт ошибку загрузки, а на {@code 0xA0 0xA1}
     * диск грузится — конкретные байты не важны, важна разница в единицу.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkLoaderPair(final Path tempDir) throws Exception {
        final byte[] image = Files.readAllBytes(new File(RESOURCE_DIR, SAMPLE_IMAGE).toPath());
        if (!DiskProfileFactory.hasLoaderPair(image)) {
            throw new AssertionError(String.format(
                    "[pair] эталон: пара %02X %02X отвергнута",
                    image[0x13FE] & 0xFF, image[0x13FF] & 0xFF));
        }

        // Значения подменяются на 0x36 0x37 — пара валидная, значит конкретные байты не важны:
        // проверяется только разница в единицу.
        final int[][] variants = {
                {0x36, 0x37},                       // эталон
                {0xA0, 0xA1},                       // другая пара, но +1
                {0x36, 0x38},                       // эталон плюс единица без базы — отказ
                {0x00, 0x00},                       // обнулено — отказ
                {0xFF, 0x00},                       // перенос через байт — проходит
        };
        final boolean[] expected = {true, true, false, false, true};
        for (int i = 0; i < variants.length; i++) {
            final byte[] data = image.clone();
            data[0x13FE] = (byte) variants[i][0];
            data[0x13FF] = (byte) variants[i][1];
            final File file = tempDir.resolve(String.format("pair_%d.odi", i)).toFile();
            Files.write(file.toPath(), data);

            if (DiskProfileFactory.hasLoaderPair(data) != expected[i]) {
                throw new AssertionError(String.format(
                        "[pair] %02X %02X: ожидалось %b",
                        variants[i][0], variants[i][1], expected[i]));
            }
            // Конвертер чужие образы принимает (их и пересобирают), а дозапись — нет.
            if (rejects(file) != null) {
                throw new AssertionError(String.format(
                        "[pair] %02X %02X: конвертер отверг образ, который умеет пересобирать",
                        variants[i][0], variants[i][1]));
            }
            final String appendProblem = CpmImageWriter.checkAppendable(file, DiskProfile.SPECIALIST_MX);
            if ((appendProblem == null) != expected[i]) {
                throw new AssertionError(String.format(
                        "[pair] %02X %02X: дозапись дала %s",
                        variants[i][0], variants[i][1], (appendProblem != null) ? appendProblem : "добро"));
            }
        }
    }

    /**
     * Пустой образ «Специалиста MX» годится для дозаписи: каталог в нём есть, файлов ещё нет,
     * а признак CP/M берётся из системной части — копирайта BDOS.
     *
     * <p>Такой образ получается, если создать диск и сразу прийти дописывать файлы: до
     * первой записи каталог полностью заполнен байтом {@code 0xE5} и читается нулём файлов.
     * Требовать хотя бы один файл нельзя — иначе в только что созданный диск ничего не попадёт.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkEmptyImageAccepted(final Path tempDir) throws Exception {
        final byte[] image = Files.readAllBytes(new File(RESOURCE_DIR, SAMPLE_IMAGE).toPath());

        // Каталог 128 записей по 32 байта — ровно как у только что созданного образа.
        final int dirOffset = DiskProfile.SPECIALIST_MX.getSystemAreaSize();
        final int dirLength = DiskProfile.SPECIALIST_MX.getDirEntries() * 32;
        final byte[] emptied = image.clone();
        Arrays.fill(emptied, dirOffset, dirOffset + dirLength, (byte) 0xE5);

        if (!CpmImageReader.readAllFiles(emptied, DiskProfile.SPECIALIST_MX).isEmpty()) {
            throw new AssertionError("[empty] в стёртом каталоге остались файлы");
        }
        if (!CpmImageReader.hasCpmSystem(emptied, DiskProfile.SPECIALIST_MX)) {
            throw new AssertionError("[empty] копирайт CP/M в системной части не найден");
        }

        final File empty = tempDir.resolve("empty.odi").toFile();
        Files.write(empty.toPath(), emptied);
        final String problem = CpmImageWriter.checkAppendable(empty, DiskProfile.SPECIALIST_MX);
        if (problem != null) {
            throw new AssertionError("[empty] пустой образ отвергнут: " + problem);
        }

        final File host = writeHostFile(tempDir, "first.txt", "first file");
        final CpmImageWriter writer = new CpmImageWriter(empty, DiskProfile.SPECIALIST_MX);
        writer.writeHostFiles(List.of(host), 0, false);
        writer.saveTo(empty);

        final List<CpmImageReader.CpmFile> after = readFiles(empty);
        if (after.size() != 1) {
            throw new AssertionError(String.format(
                    "[empty] после записи файлов стало %d вместо 1", after.size()));
        }
        final CpmImageReader.CpmFile first = findFile(after, "FIRST.TXT");
        if (!"first file".equals(dataToString(first))) {
            throw new AssertionError("[empty] тело FIRST.TXT прочитано неверно");
        }

        // Признак системной части должен отличать CP/M от RAMFOS: у RAMFOS на месте копирайта код.
        final byte[] noSystem = image.clone();
        Arrays.fill(noSystem, 0x108, 0x108 + 34, (byte) 0x00);
        if (CpmImageReader.hasCpmSystem(noSystem, DiskProfile.SPECIALIST_MX)) {
            throw new AssertionError("[empty] признак системной части не отличает чужой диск");
        }
    }

    /**
     * Русское имя файла с ПК транслитерируется в латиницу, а не заменяется подчёркиванием:
     * BDOS CP/M «Специалиста MX» имена с «_» воспринимает неоднозначно, и записанный как
     * {@code _PRIVET.TXT} файл система бы не нашла. Пробел и подчёркивание в имени —
     * разделители CCP — заменяются дефисом.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkRussianNameTranslit(final Path tempDir) throws Exception {
        final File image = copySample(tempDir, "translit");
        final File host    = writeHostFile(tempDir, "ПРИВЕТ.TXT"  , "privet mir");
        final File spaced  = writeHostFile(tempDir, "ФАЙЛ РАЗ.TXT", "one");
        final File underscore = writeHostFile(tempDir, "ФАЙЛ_РАЗ.BIN", "two");

        final CpmImageWriter writer = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        writer.writeHostFiles(Arrays.asList(host, spaced, underscore), 0, false);
        writer.saveTo(image);

        // findFile падает, если в каталоге нет файла с таким именем.
        if (!"privet mir".equals(dataToString(findFile(readFiles(image), "PRIVET.TXT")))) {
            throw new AssertionError("[translit] тело PRIVET.TXT прочитано неверно");
        }
        if (findFile(readFiles(image), "FAYL-RAZ.TXT") == null) {
            throw new AssertionError("[translit] пробел не стал дефисом: ФАЙЛ РАЗ.TXT");
        }
        if (findFile(readFiles(image), "FAYL-RAZ.BIN") == null) {
            throw new AssertionError("[translit] подчёркивание не стало дефисом: ФАЙЛ_РАЗ.BIN");
        }
    }

    /**
     * Дозапись занимает освободившиеся записи каталога: после удаления файла средствами
     * CP/M ({@code 0xE5} на всех записях-экстентах посреди каталога) новый файл встаёт
     * на его место, а не в хвост за последней живой записью — так место ищет сам BDOS.
     *
     * <p>Регрессия на поиск свободного места от конца каталога: дыры оставались незанятыми,
     * пока не заполнялся весь хвост, и добавленные файлы вставали всё дальше от начала.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkHoleInDirectoryFilled(final Path tempDir) throws Exception {
        final File image = copySample(tempDir, "hole");

        // Записи-экстенты TURBO.COM собираются до пометок удаления.
        final byte[] full   = Files.readAllBytes(image.toPath());
        final int    dirLen = DiskProfile.SPECIALIST_MX.getDirEntries() * DIR_ENTRY_SIZE;
        final List<Integer> holes = findFileSlots(
                Arrays.copyOfRange(full, DIR_FILE_OFFSET, DIR_FILE_OFFSET + dirLen), "TURBO.COM");
        if (holes.isEmpty()) {
            throw new AssertionError("[hole] TURBO.COM не найден в эталонном образе");
        }
        // Удаление средствами CP/M: каждая запись-экстент получает 0xE5 посреди каталога.
        for (final int slot : holes) {
            markDeleted(image, slot);
        }

        final CpmImageWriter writer = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        writer.writeHostFiles(List.of(writeHostFile(tempDir, "NEW.TXT", "new file")), 0, false);
        writer.saveTo(image);

        final int placed = findSlot(writer.getDirAreaRaw(), "NEW.TXT");
        if (!holes.contains(placed)) {
            throw new AssertionError(String.format(
                    "[hole] NEW.TXT встал в запись %d вместо дыры от TURBO.COM (записи %s)",
                    placed, holes));
        }
    }

    /**
     * Блоки удалённого файла возвращаются дозаписи: после пометки {@code 0xE5} его записи
     * (в том числе временный {@code $$$.SUB}, стёртый после отработки SUBMIT.COM) место
     * считается свободным, и файл, не помещавшийся на диск раньше, теперь записывается.
     *
     * <p>Регрессия на резервирование блоков за удалёнными записями: диск был «полон»,
     * хотя живых данных на нём меньше, чем вмещается.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkFreedBlocksReused(final Path tempDir) throws Exception {
        final DiskProfile profile = DiskProfile.SPECIALIST_MX;
        final File image = copySample(tempDir, "freed");

        final byte[] full   = Files.readAllBytes(image.toPath());
        final int    dirLen = profile.getDirEntries() * DIR_ENTRY_SIZE;
        final byte[] dirBefore = Arrays.copyOfRange(full, DIR_FILE_OFFSET, DIR_FILE_OFFSET + dirLen);

        final List<Integer> turboSlots = findFileSlots(dirBefore, "TURBO.COM");
        if (turboSlots.isEmpty()) {
            throw new AssertionError("[freed] TURBO.COM не найден в эталонном образе");
        }
        final Set<Integer> turboBlocks = collectSlotBlocks(dirBefore, turboSlots, profile);
        final Set<Integer> liveBlocks  = collectLiveBlocks(dirBefore, profile);

        final int dirBlocks  = (profile.getDirEntries() * DIR_ENTRY_SIZE + profile.getBlockSize() - 1)
                / profile.getBlockSize();
        final int dataBlocks = profile.totalBlocks() - dirBlocks;

        // Файл занимает всё свободное вне TURBO.COM плюс часть его же блоков: без
        // переиспользования блоков 0xE5-записей такой размер на диске не помещается.
        final int extra        = Math.min(turboBlocks.size(), 4);
        final int blocksNeeded = dataBlocks - liveBlocks.size() + extra;

        // Удаление средствами CP/M: каждая запись-экстент получает 0xE5.
        for (final int slot : turboSlots) {
            markDeleted(image, slot);
        }

        final byte[] body = new byte[blocksNeeded * profile.getBlockSize()];
        Arrays.fill(body, (byte) 'F');
        final Path big = tempDir.resolve("NEWFILL.BIN");
        Files.write(big, body);

        final CpmImageWriter writer = new CpmImageWriter(image, profile);
        writer.writeHostFiles(Collections.singletonList(big.toFile()), 0, false);
        writer.saveTo(image);

        if (findFile(readFiles(image), "NEWFILL.BIN").getData().length != body.length) {
            throw new AssertionError("[freed] NEWFILL.BIN прочитался не целиком");
        }
    }

    /**
     * Собирает номера блоков, на которые ссылаются указанные записи каталога.
     *
     * @param dirArea байты области каталога
     * @param slots   номера записей
     * @param profile раскладка образа
     * @return номера блоков
     */
    private static Set<Integer> collectSlotBlocks(final byte[]         dirArea,
                                                  final List<Integer>  slots,
                                                  final DiskProfile    profile) {
        final Set<Integer> blocks   = new HashSet<>();
        final boolean      is16Bit  = profile.is16BitBlockPointers();
        final int          pointers = is16Bit ? 8 : 16;
        for (final int slot : slots) {
            final int off = slot * DIR_ENTRY_SIZE;
            for (int p = 0; p < pointers; p++) {
                final int blk = is16Bit
                        ? (dirArea[off + 16 + p * 2] & 0xFF) | ((dirArea[off + 17 + p * 2] & 0xFF) << 8)
                        :  (dirArea[off + 16 + p] & 0xFF);
                if (blk > 0) {
                    blocks.add(blk);
                }
            }
        }
        return blocks;
    }

    /**
     * Собирает блоки всех живых записей каталога (код пользователя 0–15).
     *
     * @param dirArea байты области каталога
     * @param profile раскладка образа
     * @return номера блоков
     */
    private static Set<Integer> collectLiveBlocks(final byte[] dirArea, final DiskProfile profile) {
        final Set<Integer> blocks = new HashSet<>();
        for (int i = 0; i < profile.getDirEntries(); i++) {
            if ((dirArea[i * DIR_ENTRY_SIZE] & 0xFF) <= 15) {
                blocks.addAll(collectSlotBlocks(dirArea, Collections.singletonList(i), profile));
            }
        }
        return blocks;
    }

    /**
     * Возвращает причину, по которой GUI конвертации не отдаст файл конвертеру, — тем же
     * вызовом, которым пользуется обработчик меню.
     *
     * @param file файл образа
     * @return текст отказа или null, если образ распознан
     */
    private static String rejects(final File file) {
        try {
            DiskProfileFactory.detect(file);
            return null;
        } catch (final IOException e) {
            return e.getLocalizedMessage();
        }
    }

    /**
     * {@link CpmImageWriter#findNameConflicts} и {@link CpmImageWriter#containsHostFiles}:
     * конфликты находятся до записи, а сверка знает про копию {@code ~1} и про приведение 8.3.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkContainsHostFiles(final Path tempDir) throws Exception {
        final File image = copySample(tempDir, "conflicts");
        final File turbo = writeHostFile(tempDir, "TURBO.COM", "body");
        final File fresh = writeHostFile(tempDir, "newfile.txt", "body");

        final CpmImageWriter writer = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        final List<String> conflicts = writer.findNameConflicts(Arrays.asList(turbo, fresh), 0);
        if ((conflicts.size() != 1) || !"TURBO.COM".equals(conflicts.getFirst())) {
            throw new AssertionError("[conflicts] ожидался один конфликт TURBO.COM, получено " + conflicts);
        }

        // Длинное имя усекается до существующего в образе — совпадение обязано найтись,
        // иначе файл молча лёг бы копией TURBO~1.COM без вопроса.
        final List<String> truncated = writer.findNameConflicts(
                List.of(writeHostFile(tempDir, "TURBO.COMMAND", "body")), 0);
        if ((truncated.size() != 1) || !"TURBO.COM".equals(truncated.getFirst())) {
            throw new AssertionError("[conflicts] усечение TURBO.COMMAND -> TURBO.COM не найдено: " + truncated);
        }

        // Два длинных имени из одного пакета сходятся в одно 8.3 — это тоже совпадение.
        final List<String> inBatch = writer.findNameConflicts(Arrays.asList(
                writeHostFile(tempDir, "LONGFILE1.TXT", "a"),
                writeHostFile(tempDir, "LONGFILE2.TXT", "b")), 0);
        if ((inBatch.size() != 1) || !"LONGFILE.TXT".equals(inBatch.getFirst())) {
            throw new AssertionError("[conflicts] коллизия внутри пакета не найдена: " + inBatch);
        }

        // Режим замены: имя должно совпасть как есть.
        writer.writeHostFiles(Arrays.asList(turbo, fresh), 0, true);
        final List<CpmImageReader.CpmFile> readBack =
                CpmImageReader.readAllFiles(writer.getImageData(), DiskProfile.SPECIALIST_MX);
        if (!CpmImageWriter.containsHostFiles(Arrays.asList(turbo, fresh), readBack, true)) {
            throw new AssertionError("[conflicts] замена не подтверждена сверкой каталога");
        }

        // Режим копии: TURBO.COM остаётся, новый файл получает TURBO~1.COM — сверка обязана это принять.
        final File copy = writeHostFile(tempDir, "TURBO.COM", "copy body");
        final CpmImageWriter copyWriter = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        copyWriter.writeHostFiles(List.of(copy), 0, false);
        final List<CpmImageReader.CpmFile> afterCopy =
                CpmImageReader.readAllFiles(copyWriter.getImageData(), DiskProfile.SPECIALIST_MX);
        if (!CpmImageWriter.containsHostFiles(List.of(copy), afterCopy, false)) {
            throw new AssertionError("[conflicts] копия с суффиксом ~1 не засчитана сверкой");
        }

        // Повторная копия, когда TURBO.COM и TURBO~1.COM уже есть — должна получить TURBO~2.COM и пройти сверку
        copyWriter.saveTo(image);
        final File secondCopy = writeHostFile(tempDir, "TURBO.COM", "second copy body");
        final CpmImageWriter secondCopyWriter = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        secondCopyWriter.writeHostFiles(List.of(secondCopy), 0, false);
        final List<CpmImageReader.CpmFile> afterSecondCopy =
                CpmImageReader.readAllFiles(secondCopyWriter.getImageData(), DiskProfile.SPECIALIST_MX);
        if (!CpmImageWriter.containsHostFiles(List.of(secondCopy), afterSecondCopy, false)) {
            throw new AssertionError("[conflicts] вторая копия с суффиксом ~2 не засчитана сверкой");
        }
        if (findFile(afterSecondCopy, "TURBO~2.COM") == null) {
            throw new AssertionError("[conflicts] TURBO~2.COM не появился в каталоге");
        }
    }

    /**
     * Дозапись после того, как CP/M удалила файл: удалённая запись помечена {@code 0xE5}
     * посреди каталога, и новая запись должна лечь на её место, не затирая ничего за ней.
     *
     * <p>Это регрессия на реальную потерю данных: дозапись шла от первой записи, чей код
     * пользователя больше 15, а {@code 0xE5} тоже больше 15. Хвостом каталога считалась
     * первая же освобождённая запись, и всё за ней (в том числе добавленное в прошлый
     * заход) при следующей записи превращалось в {@code 0xE5}.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkAppendAfterDeleted(final Path tempDir) throws Exception {
        final File image = copySample(tempDir, "deleted");

        // Эталон — диск с загруженным Turbo Pascal: каталог полон, свободных записей нет.
        // Освобождаем три последние живые записи — так CP/M оставляет место за собой
        // после удаления файлов, и новый файл ложится уже в хвост каталога.
        markDeleted(image, LAST_LIVE_SLOT - 2);
        markDeleted(image, LAST_LIVE_SLOT - 1);
        markDeleted(image, LAST_LIVE_SLOT);

        // Сессия 1: два файла занимают первые два освобождённых места.
        final CpmImageWriter first = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        first.writeHostFiles(Arrays.asList(
                writeHostFile(tempDir, "AAA.TXT", "aaaa"),
                writeHostFile(tempDir, "BBB.TXT", "bbbb")), 0, false);
        final byte[] dirArea = first.getDirAreaRaw();
        first.saveTo(image);
        if ((dirArea[(LAST_LIVE_SLOT - 2) * DIR_ENTRY_SIZE] & 0xFF) > 15) {
            throw new AssertionError("[deleted] AAA.TXT не лёг в освобождённую запись");
        }

        // CP/M удаляет последний файл (BBB.TXT), оставляя на его месте 0xE5.
        final int last = findSlot(dirArea, "BBB.TXT");
        if (last < 0) {
            throw new AssertionError("[deleted] не нашлось записи только что добавленных файлов");
        }
        markDeleted(image, last);

        // Сессия 2: новый файл должен лечь на освободившееся место.
        final CpmImageWriter second = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        second.writeHostFiles(List.of(writeHostFile(tempDir, "CCC.TXT", "cccc")), 0, false);
        second.saveTo(image);

        final List<String> names = readFileNames(image);
        if (!names.contains("AAA.TXT")) {
            throw new AssertionError("[deleted] добавленный в прошлой сессии AAA.TXT исчез");
        }
        if (!names.contains("CCC.TXT")) {
            throw new AssertionError("[deleted] новый файл CCC.TXT не появился");
        }
        if (names.contains("BBB.TXT")) {
            throw new AssertionError("[deleted] удалённый BBB.TXT вернулся в каталог");
        }
        if (!"aaaa".equals(dataToString(findFile(readFiles(image), "AAA.TXT")))) {
            throw new AssertionError("[deleted] тело AAA.TXT испорчено дозаписью");
        }
    }

    /**
     * Файл с именем удалённого можно положить заново, и его можно снова прочитать.
     *
     * <p>После удаления запись остаётся на месте с пометкой {@code 0xE5}: повторная загрузка
     * файла должна достаться ей, а не уехать за неё с ещё одной лишней записью.
     *
     * @param tempDir временный каталог
     * @throws Exception если проверка не прошла
     */
    private static void checkCopyOfDeletedFile(final Path tempDir) throws Exception {
        final File image = copySample(tempDir, "reload");

        // В эталоне каталог полон: место появляется только после удаления файла.
        markDeleted(image, LAST_LIVE_SLOT);

        final CpmImageWriter first = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        first.writeHostFiles(List.of(writeHostFile(tempDir, "OLD.TXT", "old body")), 0, false);
        final byte[] dirArea = first.getDirAreaRaw();
        first.saveTo(image);

        final int slot = findSlot(dirArea, "OLD.TXT");
        if (slot < 0) {
            throw new AssertionError("[reload] не нашлось записи OLD.TXT");
        }
        markDeleted(image, slot);

        final CpmImageWriter second = new CpmImageWriter(image, DiskProfile.SPECIALIST_MX);
        // Имени в каталоге нет — конфликта быть не должно, файл ложится на место старого.
        if (!second.findNameConflicts(
                List.of(writeHostFile(tempDir, "OLD.TXT", "new body")), 0).isEmpty()) {
            throw new AssertionError("[reload] удалённое имя сочтено конфликтом");
        }
        second.writeHostFiles(List.of(writeHostFile(tempDir, "OLD.TXT", "new body")), 0, false);
        second.saveTo(image);

        final int slotAfter = findSlot(second.getDirAreaRaw(), "OLD.TXT");
        if (slotAfter != slot) {
            throw new AssertionError(String.format(
                    "[reload] файл лёг в запись %d вместо освобождённой %d", slotAfter, slot));
        }
        if (!"new body".equals(dataToString(findFile(readFiles(image), "OLD.TXT")))) {
            throw new AssertionError("[reload] тело OLD.TXT прочитано неверно");
        }
    }

    /**
     * Ищет в каталоге запись с заданным именем в форме 8.3.
     *
     * @param dirArea байты области каталога
     * @param name    имя файла
     * @return номер записи или {@code -1}
     * @throws Exception если строку имени не удалось собрать
     */
    private static int findSlot(final byte[] dirArea, final String name) {
        final List<Integer> slots = findFileSlots(dirArea, name);
        return slots.isEmpty() ? -1 : slots.getFirst();
    }

    /**
     * Ищет все записи-экстенты файла с заданным именем.
     *
     * @param dirArea байты области каталога
     * @param name    имя файла
     * @return номера записей (пустой список, если файл не найден)
     */
    private static List<Integer> findFileSlots(final byte[] dirArea, final String name) {
        final int dot  = name.lastIndexOf('.');
        final String base = cpmField(name.substring(0, dot), 8);
        final String ext  = cpmField(name.substring(dot + 1), 3);
        final String key  = base + ext;
        final List<Integer> slots = new ArrayList<>();
        for (int i = 0; (i + 1) * DIR_ENTRY_SIZE <= dirArea.length; i++) {
            final int off = i * DIR_ENTRY_SIZE;
            final StringBuilder sb = new StringBuilder(11);
            for (int j = 0; j < 11; j++) {
                sb.append((char) (dirArea[off + 1 + j] & 0x7F));
            }
            if (key.equalsIgnoreCase(sb.toString())) {
                slots.add(i);
            }
        }
        return slots;
    }

    /**
     * Дополняет часть имени 8.3 пробелами, как это делает каталог CP/M.
     *
     * @param value  часть имени
     * @param length длина поля
     * @return поле каталога
     */
    private static String cpmField(final String value, final int length) {
        final StringBuilder sb = new StringBuilder(value.toUpperCase());
        while (sb.length() < length) {
            sb.append(' ');
        }
        return sb.toString();
    }

    /**
     * Помечает запись каталога удалённой так, как это делает CP/M: код пользователя {@code 0xE5}.
     *
     * @param image файл образа
     * @param slot  номер записи каталога
     * @throws IOException если образ не читается или не пишется
     */
    private static void markDeleted(final File image, final int slot) throws IOException {
        final byte[] data = Files.readAllBytes(image.toPath());
        final int offset  = DIR_FILE_OFFSET + (slot * DIR_ENTRY_SIZE);
        if ((offset < 0) || (offset >= data.length)) {
            throw new AssertionError("[deleted] запись " + slot + " вне образа");
        }
        data[offset] = (byte) 0xE5;
        Files.write(image.toPath(), data);
    }

    /**
     * Копирует эталонный образ под новым именем во временный каталог.
     *
     * @param tempDir временный каталог
     * @param tag     приставка имени копии
     * @return копия образа
     * @throws IOException если скопировать не удалось
     */
    private static File copySample(final Path tempDir, final String tag) throws IOException {
        final File source = new File(RESOURCE_DIR, SAMPLE_IMAGE);
        if (!source.isFile()) {
            throw new AssertionError("Нет эталонного образа: " + source.getPath());
        }
        final Path copy = tempDir.resolve(tag + "_" + SAMPLE_IMAGE);
        Files.copy(source.toPath(), copy);
        return copy.toFile();
    }

    /**
     * Создаёт файл с ПК во временном каталоге.
     *
     * @param tempDir временный каталог
     * @param name    имя файла
     * @param body    содержимое
     * @return созданный файл
     * @throws IOException если файл не записался
     */
    private static File writeHostFile(final Path tempDir, final String name, final String body) throws IOException {
        // Во временном каталоге файла ровно с тем именем, что увидит пользователь:
        // копия эталонного образа иначе займёт место в выборе файлов.
        final Path path = tempDir.resolve(name);
        Files.writeString(path, body, StandardCharsets.US_ASCII);
        return path.toFile();
    }

    /**
     * Читает образ по профилю «Специалиста MX».
     *
     * @param image файл образа
     * @return список файлов
     * @throws IOException если образ не читается
     */
    private static List<CpmImageReader.CpmFile> readFiles(final File image) throws IOException {
        return new CpmImageReader(image, DiskProfile.SPECIALIST_MX).readAllFiles();
    }

    /**
     * Возвращает имена файлов образа.
     *
     * @param image файл образа
     * @return имена
     * @throws IOException если образ не читается
     */
    private static List<String> readFileNames(final File image) throws IOException {
        final List<String> names = new ArrayList<>();
        for (final CpmImageReader.CpmFile file : readFiles(image)) {
            names.add(file.getName());
        }
        return names;
    }

    /**
     * Ищет файл по имени.
     *
     * @param files файлы образа
     * @param name  имя
     * @return найденный файл
     */
    private static CpmImageReader.CpmFile findFile(final List<CpmImageReader.CpmFile> files,
                                                   final String name) {
        // Сравнение без регистра: образ пишется из копии эталона, а имена в эталонах
        // встречаются строчными (в microdos.kdi есть «aa»), и сверка не должна зависеть
        // от того, каким регистром набран эталон.
        for (final CpmImageReader.CpmFile file : files) {
            if (name.equalsIgnoreCase(file.getName())) {
                return file;
            }
        }
        throw new AssertionError("Файл не найден в образе: " + name);
    }

    /**
     * Переводит тело файла в строку до первого {@code 0x00} (хвост CP/M дополняет байтом 0x1A).
     *
     * @param file файл образа
     * @return строка тела
     */
    private static String dataToString(final CpmImageReader.CpmFile file) {
        final byte[] data = file.getData();
        int len = 0;
        while ((len < data.length) && (data[len] != 0x00) && (data[len] != (byte) 0x1A)) {
            len++;
        }
        return new String(data, 0, len);
    }

    /**
     * Удаляет временный каталог рекурсивно.
     *
     * @param dir каталог
     * @throws IOException если удалить не удалось
     */
    private static void deleteRecursively(final Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (final Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException _) {
                            // временный каталог — не повод валить проверку
                        }
                    });
        }
    }
}
