package ru.avsh.specialist.mx.cpm;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/**
 * Пишет файлы в образ диска CP/M.
 *
 * <p>Образ можно взять уже существующий (дописать файлы в готовый диск) или создать заново —
 * чистым либо с системными дорожками из ресурсов проекта. Файлы раскладываются по первым
 * свободным блокам, каждая запись каталога описывает свой экстент; имя приводится к форме 8.3,
 * а при конфликте имён подбирается суффикс {@code ~1}, {@code ~2}… (до {@code ~999}).
 *
 * <p>Размер файла ограничен не только местом на диске. {@code MAX_FILE_SIZE} (8 МБ) —
 * верхняя граница адресуемости CP/M 2.2: номер экстента собирается из пяти бит {@code EX}
 * и шести бит {@code S2}, то есть 2048 значений по 16 КБ. Реальный предел на конкретном
 * образе ниже: программа читает файл в 64 КБ адресного пространства, а запись каталога
 * с {@code blockSize / 128 * 16} записями по 128 байт вмещает 16 КБ при блоке 1024,
 * 32 КБ при 2048 и 64 КБ при 4096. Поэтому «.COM больше 64 КБ» проверяется не здесь,
 * а на стороне CP/M, и таких файлов в поддерживаемых форматах всё равно не бывает.
 *
 * <p>Известное ограничение: маска экстента {@code EXM} при записи не применяется —
 * номер экстента растёт простым шагом {@code extIdx * (exm + 1)}. Для блоков 1024 и 2048
 * это совпадает с {@code EX} и {@code S2}, как их читает {@link CpmImageReader}, поэтому
 * диски «Специалиста MX» (блок 2048) и Osborne (блок 2048) собираются верно. Для блока 4096
 * маска экстента в записи должна кодировать позицию внутри «экстента» иначе, поэтому
 * такие образы собирались бы неверно — раскладки с блоком 4096 в {@link DiskProfileFactory}
 * нет; GUI всегда пишет в {@link DiskProfile#SPECIALIST_MX}.
 *
 * @author -=AVSh=-
 */
public final class CpmImageWriter {
    /**
     * Разрешаем латиницу в обоих регистрах, цифры и безопасные спецсимволы CP/M — те,
     * что не являются разделителями командного процессора и стандартных утилит:
     * {@code ! # $ % & ' ( ) + - ~ ^}. Запрещены и потому заменяются: пробел, «_», «=»
     * и прочие знаки препинания — разделители CCP; запятая и квадратные скобки —
     * разделители PIP/STAT; звёздочка и вопрос — маски; кавычка — спецсимвол ED/SUBMIT;
     * слэши, фигурные скобки, «{@code |}» и гравис — на советских машинах с КОИ-7
     * на этих кодах лежат русские буквы.
     *
     * <p>Строчная латиница законна, и образы ей пользуются (в {@code microdos.kdi}
     * есть файл {@code aa}). Если бы строчные буквы заменялись подчёркиванием, круглая
     * сверка портила бы имя, а BDOS вёл бы себя иначе, чем ожидает пользователь.
     */
    private static final String INVALID_CPM_CHARS = "[^A-Za-z0-9$#@!%&'()\\-~^+]";
    /**
     * Символ, которым заменяется всё недопустимое в имени. Подчёркивание (0x5F) — разделитель
     * CCP: файл с «_» в имени из командной строки не адресуется (DIR, ERA, REN, TYPE, PIP его
     * не находят). Дефис — из числа 100% безопасных символов, поэтому замена идёт на него.
     */
    private static final char SUBSTITUTE_CHAR = '-';
    /** Байт заполнения хвоста кластера — код конца файла в текстовых файлах CP/M. */
    private static final byte EOF_BYTE = (byte) 0x1A;
    /**
     * Русские буквы и их латинские соответствия, попарно: кириллица в наборе имени CP/M
     * недопустима, а BDOS «Специалиста MX» имена с подчёркиванием воспринимает неоднозначно
     * и такие файлы не находит. Поэтому русское имя при добавлении файлов с ПК переводится
     * в латиницу, и только прочие недопустимые символы заменяются дефисом.
     *
     * <p>Буквы без звука («ъ», «ь») опускаются; многобуквенные сочетания («ж»→«zh»,
     * «щ»→«shch», «ц»→«ts») съедают лимит 8 символов, поэтому длинное русское имя после
     * транслита усекается, как и любое другое.
     */
    private static final String   RU_LOWER = "абвгдеёжзийклмнопрстуфхцчшщъыьэюя";
    private static final String[] LAT_LOWER = {
            "a", "b" , "v", "g", "d", "e", "e"  , "zh",
            "z", "i" , "y", "k", "l", "m", "n"  , "o" ,
            "p", "r" , "s", "t", "u", "f", "x"  , "ts",
            "ch", "sh", "shch", "", "y", "", "e", "yu", "ya"
    };
    /** Таблица транслитерации в обоих регистрах: имена с ПК приходят прописными. */
    private static final Map<Character, String> TRANSLIT = buildTranslit();
    /** Бит «только чтение» в байте 9 записи каталога (младший бит поля {@code T1}) — по документации
     * CP/M 2.2 атрибут ставится на первый символ расширения.
     */
    private static final int ATTR_READ_ONLY = 0x80;
    /** Бит «системный» в байте 10 записи каталога (младший бит поля {@code T2}). */
    private static final int ATTR_SYSTEM    = 0x80;
    /** Предел номера экстента: он занимает пять бит в байте EX и шесть в байте S2. */
    private static final int EXTENT_MASK_EX = 0x1F;
    private static final int EXTENT_MASK_S2 = 0x3F;
    /** Сколько раз пробуем подобрать уникальное имя с суффиксом {@code ~N}. */
    private static final int MAX_UNIQUE_NAME_ATTEMPTS = 999;
    /**
     * Верхняя граница адресуемости файла в CP/M 2.2: номер экстента — пять бит {@code EX}
     * и шесть бит {@code S2}, то есть 2048 номеров по 16 КБ в записи каталога (8 МБ).
     * Предел одного файла на конкретном образе ниже — см. описание класса.
     */
    private static final int MAX_FILE_SIZE = 8 * 1024 * 1024;

    private final byte[]      fImage  ;
    private final DiskProfile fProfile;
    private final BlockLayout fLayout ;

    /**
     * Открывает существующий (например, шаблонный загрузочный) образ для дозаписи файлов.
     *
     * @param existingImage файл существующего образа
     * @param profile       раскладка образа
     * @throws IOException если файл образа не читается
     */
    public CpmImageWriter(final File existingImage, final DiskProfile profile) throws IOException {
        this.fImage   = Files.readAllBytes(existingImage.toPath());
        this.fProfile = profile;
        this.fLayout  = new BlockLayout(profile);
    }

    /**
     * Создаёт пустой отформатированный образ, заполненный байтами 0xE5.
     *
     * @param profile раскладка образа
     */
    public CpmImageWriter(final DiskProfile profile) {
        this.fProfile = profile;
        this.fLayout  = new  BlockLayout(profile);
        this.fImage   = new  byte[profile.getImageSize()];
        Arrays.fill(fImage, (byte) CpmFormat.FREE_BYTE);
    }

    /**
     * Создаёт пустой образ с загрузчиком, BDOS и BIOS из ресурсов проекта: системные дорожки
     * берутся из ресурса, каталог и место под файлы заполняются 0xE5.
     *
     * @param profile          формат образа; системная область должна совпадать по размеру с ресурсом
     * @param withSystemTracks true — образ загрузочный, false — только 0xE5 на всём диске
     * @throws IOException если системные дорожки запрошены, а ресурс недоступен
     */
    public CpmImageWriter(final DiskProfile profile, final boolean withSystemTracks) throws IOException {
        this.fProfile = profile;
        this.fLayout  = new BlockLayout(profile);
        if (withSystemTracks) {
            this.fImage = CpmSystemTracks.blankImage(profile);
        } else {
            this.fImage = new byte[profile.getImageSize()];
            Arrays.fill(fImage, (byte) CpmFormat.FREE_BYTE);
        }
    }

    /**
     * Проверяет, что каждый файл с ПК нашёлся в каталоге образа.
     *
     * <p>Сверяется по ключу 8.3, а не по сырому имени: после записи имя могло поменяться
     * (приведение к 8.3, суффикс {@code ~N}), но база и расширение должны совпасть.
     *
     * @param hostFiles файлы с ПК (папки пропускаются, как и в {@link #writeHostFiles})
     * @param readBack  файлы, прочитанные из готового образа
     * @param overwrite true — режим замены, иначе имена могли получить суффикс
     * @return true — все файлы на месте
     */
    public static boolean containsHostFiles(final List<File>                  hostFiles,
                                            final List<CpmImageReader.CpmFile> readBack,
                                            final boolean                     overwrite) {

        final Set<String> written = new HashSet<>();
        for (final CpmImageReader.CpmFile file : readBack) {
            written.add(cpmNameKey(file.getName()));
        }
        for (final File hostFile : hostFiles) {
            if ((hostFile == null) || !hostFile.isFile()) {
                continue;
            }
            final String key = cpmNameKey(hostFile.getName());
            if (!written.contains(key) && (overwrite || !containsNumberedCopy(written, key))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Проверяет, есть ли среди записанных имён любая копия вида {@code PREFIX~N.EXT} (от ~1 до ~999).
     *
     * @param written множество ключей {@code NAME.EXT}, прочитанных из образа
     * @param key     исходный ключ {@code NAME.EXT}
     * @return true — найдена копия с суффиксом {@code ~N}
     */
    private static boolean containsNumberedCopy(final Set<String> written, final String key) {
        final int    dot  = key.lastIndexOf('.');
        final String base = (dot >= 0) ? key.substring(0, dot) : key;
        final String ext  = (dot >= 0) ? key.substring(dot + 1) : "";

        for (int index = 1; index <= MAX_UNIQUE_NAME_ATTEMPTS; index++) {
            final String suffix = "~" + index;
            final int    maxLen =  8  - suffix.length();
            final String prefix = (base.length() > maxLen) ? base.substring(0, maxLen) : base;
            if (written.contains(prefix + suffix + "." + ext)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Проверяет, что образ можно принять для дозаписи файлов.
     *
     * <p>Кроме существования и защиты от записи проверяется, что образ читается по нужной
     * раскладке: {@code .odi} — просто посекторный дамп, и в том же формате лежат диски
     * других ОС, поэтому одной длины файла мало. Образ, в котором нет ни файлов, ни системной
     * части CP/M (копирайта BDOS), отклоняется: писать в него значило бы разложить записи
     * по чужим блокам. Пустой образ «Специалиста» проверку проходит: файлов в нём нет,
     * но системная часть на месте.
     *
     * @param image   файл образа
     * @param profile раскладка, в которую собираемся писать
     * @return null, если образ годен, иначе текст причины для показа пользователю
     */
    public static String checkAppendable(final File image, final DiskProfile profile) {
        if (!image.isFile()) {
            return String.format("Файл образа не найден: %s", image.getPath());
        }
        if (!image.canWrite()) {
            return String.format("Файл образа защищён от записи: %n%s", image.getPath());
        }
        final String result = String.format("Неверный формат образа: %s (%d байт)%n%n" +
                    "Добавлять файлы можно только в CP/M-образ «%s» размером %d байт." ,
                image.getName(), image.length(), profile.getName(), profile.getImageSize());
        if (image.length() != profile.getImageSize()) {
            return result;
        }

        try {
            final byte[] data = Files.readAllBytes(image.toPath());

            // Пара байтов загрузчика проверяется первой: она отвечает на вопрос «запустится
            // ли диск на «Специалисте MX», и для дозаписи он важнее «есть ли каталог CP/M».
            // Диск другой машины дописывать нельзя: загрузчик в нём останется чужим, и образ
            // так и не загрузится — конвертер для этого и существует.
            //
            // В сообщении не называются ни проверяемое смещение, ни сами байты: пользователю
            // оно ничего не даёт, а подсказку «какие два байта правят диск» он получает даром.
            if (!DiskProfileFactory.hasLoaderPair(data)) {
                return String.format(
                        "Файл образа не подходит: %s%n%n"
                                + "Это не образ от «Специалиста MX»: его загрузчик эмулятор "
                                + "не примет, и такой диск не запустится. Дописывать в него "
                                + "файлы нельзя — сначала пересоберите его конвертером.",
                        image.getName());
            }

            // Настоящая проверка формата — у фабрики: она же смотрит, что по смещению каталога
            // лежат записи каталога CP/M, а не файловая система другого вида (диск другой ОС в .odi).
            final DiskProfile detected = DiskProfileFactory.detect(image);
            if (!detected.getName().equals(profile.getName())) {
                return result;
            }
            // Каталог или копирайт в системной области — любой из двух: у только что созданного
            // образа каталог есть, но файлов в нём ещё нет, и требовать хотя бы один файл нельзя.
            // Образ уже прочитан в data, поэтому повторное чтение с диска не нужно.
            if (CpmImageReader.readAllFiles(data, profile).isEmpty() && !CpmImageReader.hasCpmSystem(data, profile)) {
                return result;
            }
        } catch (final IOException e) {
            return String.format("Файл образа не подходит: %s%n%n%s", image.getName(), e.getMessage());
        } catch (final RuntimeException e) {
            return String.format("Не удалось прочитать образ: %s%n%s", image.getName(), e);
        }
        return null;
    }

    /**
     * Приводит файлы с ПК к CP/M-файлам: папки пропускаются, имя — в верхнем регистре,
     * «только чтение» берётся у файла на ПК.
     *
     * @param hostFiles  файлы с ПК
     * @param userNumber номер области пользователя CP/M
     * @return CP/M-файлы для записи
     * @throws IOException если файл с ПК не читается
     */
    private static List<CpmImageReader.CpmFile> toCpmFiles(final List<File> hostFiles, final int userNumber) throws IOException {
        final List<CpmImageReader.CpmFile> cpmFiles = new ArrayList<>();
        for (final File hostFile : hostFiles) {
            if ((hostFile == null) || !hostFile.isFile()) {
                continue;
            }
            final byte[] data = Files.readAllBytes(hostFile.toPath());
            cpmFiles.add(new CpmImageReader.CpmFile(
                    // Имя с ПК приводится к верхнему регистру здесь: имена из каталога
                    // пишутся обратно как есть, чтобы не менять байты записи диска.
                    hostFile.getName().toUpperCase(Locale.ROOT),
                    userNumber & CpmFormat.MAX_USER_NUMBER,
                    !hostFile.canWrite(),
                    false,
                    data
            ));
        }
        return cpmFiles;
    }

    /**
     * Приводит имя файла к ключу сравнения: 8.3, верхний регистр, с заменой символов так же,
     * как их заменяет читатель: символ {@code |} в каталоге читается как {@code _},
     * и сверка должна видеть оба одинаково.
     *
     * @param name имя файла
     * @return ключ в виде {@code NAME.EXT}
     */
    private static String cpmNameKey(final String name) {
        final String[] parts = format83Name(name);
        return parts[0].trim()
                         .replaceAll (CpmImageReader.INVALID_HOST_CHARS, "_")
                         .toUpperCase(Locale.ROOT)
                + "."
                + parts[1].trim()
                          .replaceAll (CpmImageReader.INVALID_HOST_CHARS, "_")
                          .toUpperCase(Locale.ROOT);
    }

    /**
     * Возвращает номер записи, следующей за последней живой записью каталога.
     *
     * <p>Пометку {@code 0xE5} записью каталога считать нельзя: CP/M ставит её на месте
     * удалённого файла где угодно в каталоге. Из-за этого хвостом считалась первая же
     * освобождённая запись, и всё, что стояло за ней (в том числе только что добавленные
     * файлы), при следующей записи затиралось байтом {@code 0xE5}.
     *
     * @param dirArea байты области каталога
     * @param limit   число записей в профиле
     * @return номер первой записи за последней живой ({@code limit}, если за ней ничего нет)
     */
    private static int liveEntriesLimit(final byte[] dirArea, final int limit) {
        int lastLive = -1;
        for (int i = 0; i < limit; i++) {
            final int status = dirArea[i * CpmFormat.DIR_ENTRY_SIZE] & 0xFF;
            if (status <= CpmFormat.MAX_USER_NUMBER) {
                lastLive = i;
            }
        }
        return lastLive + 1;
    }

    /**
     * Приводит имя файла к форме 8.3: русские буквы — латиницей, недопустимые символы CP/M —
     * дефисом, дополнение пробелами. Регистр не меняется — его приводит вызывающая
     * сторона.
     *
     * @param rawName исходное имя
     * @return имя и расширение, каждое дополнено пробелами до 8 и 3 символов
     */
    private static String[] format83Name(final String rawName) {
        // Верхний регистр здесь не ставится: этим же методом идёт круговая сверка имён,
        // взятых из каталога (в microdos.kdi есть файл «aa»), а смена регистра изменила бы
        // байты записи. Имена с ПК приводит к верхнему регистру вызывающая сторона.
        final String upper = transliterate(rawName.trim());
        final int    dot   = upper.lastIndexOf('.');
        String namePart = (dot >= 0) ? upper.substring(0, dot) : upper;
        String extPart  = (dot >= 0) ? upper.substring(dot + 1) : "";

        namePart = namePart.replaceAll(INVALID_CPM_CHARS, String.valueOf(SUBSTITUTE_CHAR));
        extPart  =  extPart.replaceAll(INVALID_CPM_CHARS, String.valueOf(SUBSTITUTE_CHAR));

        if (namePart.isEmpty()) {
            namePart = String.valueOf(SUBSTITUTE_CHAR);
        }

        final String paddedName = String.format("%-8s", namePart).substring(0, 8);
        final String paddedExt  = String.format("%-3s",  extPart).substring(0, 3);

        // Запятая в конце имени или расширения — признак удалённого файла (стандартное
        // расширение CP/M для «стёртого»). Имя TEST.BIN превратилось бы в невидимую запись,
        // поэтому запятые заменяются дефисом.
        return new String[]{paddedName.replace(',', SUBSTITUTE_CHAR), paddedExt.replace(',', SUBSTITUTE_CHAR)};
    }

    /**
     * Раскладывает имя из каталога образа по полям 8.3 без чистки: пересборка обязана
     * сохранять байты записи как есть (в эталонах есть имена со спецсимволами — например,
     * {@code M8250_43.ASM} из bstam.img), поэтому здесь только разделение по точке и паддинг.
     *
     * @param rawName имя файла из читателя образа
     * @return имя и расширение, каждое дополнено пробелами до 8 и 3 символов
     */
    private static String[] passDirectoryName(final String rawName) {
        final int dot   = rawName.lastIndexOf('.');
        String namePart = ((dot >= 0) ? rawName.substring(0, dot) : rawName).trim();
        String extPart  = ((dot >= 0) ? rawName.substring(dot + 1) : "").trim();

        namePart = String.format("%-8s", namePart).substring(0, 8);
        extPart  = String.format("%-3s",  extPart).substring(0, 3);
        return new String[]{namePart, extPart};
    }

    /**
     * Переводит русские буквы в латиницу, остальные символы оставляет как есть.
     *
     * @param name имя файла
     * @return имя, где кириллица заменена латиницей
     */
    private static String transliterate(final String name) {
        final StringBuilder out = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            final String lat = TRANSLIT.get( name.charAt(i));
            out.append((lat != null) ? lat : name.charAt(i));
        }
        return out.toString();
    }

    /**
     * Собирает таблицу транслитерации в обоих регистрах.
     *
     * @return карта «русская буква — латинская замена»
     */
    private static Map<Character, String> buildTranslit() {
        final Map<Character, String> map = HashMap.newHashMap(RU_LOWER.length() * 2);
        for (int i = 0;    i < RU_LOWER.length(); i++) {
            final char lower = RU_LOWER.charAt(i);
            map.put(lower, LAT_LOWER[i]);
            map.put(Character.toUpperCase(lower), LAT_LOWER[i].toUpperCase(Locale.ROOT));
        }
        return map;
    }

    /**
     * Записывает список CP/M-файлов в образ с защитой от перезатирания внутри одного пакета.
     *
     * @param files     файлы для записи
     * @param overwrite true — заменять существующие файлы, false — подбирать новое имя
     * @throws IOException если на диске нет места или каталог заполнен
     */
    public void writeFiles(final List<CpmImageReader.CpmFile> files, final boolean overwrite) throws IOException {
        final Set<String> writtenInBatch = new HashSet<>();
        // Каталог читается один раз на весь пакет. Если читать его заново перед каждым файлом,
        // второй файл увидит каталог, куда первый уже лёг на место освобождённой записи, —
        // и граница живых записей сдвинется, обрезав всё, что лежит за ней.
        final byte[] dirArea = readDirArea();
        for (final CpmImageReader.CpmFile file : files) {
            writeFileInternal(file, overwrite, writtenInBatch, dirArea);
        }
        writeDirArea(dirArea);
    }

    /**
     * Импортирует обычные файлы с диска ПК напрямую в образ.
     *
     * @param hostFiles  список файлов на ПК (папки пропускаются)
     * @param userNumber номер области пользователя CP/M (обычно 0)
     * @param overwrite  перезаписывать ли уже существующие в образе файлы
     * @throws IOException если на диске нет места или каталог заполнен
     */
    public void writeHostFiles(final List<File> hostFiles, final int userNumber, final boolean overwrite) throws IOException {
        writeFiles(toCpmFiles(hostFiles, userNumber), overwrite);
    }

    /**
     * Возвращает имена из списка файлов с ПК, которые уже есть в образе в этой области
     * пользователя — то, из-за чего вызывающая сторона должна спросить, заменить файлы
     * или дописать копии.
     *
     * <p>Сравнение идёт по имени, которое файл получит в каталоге ({@link #cpmNameKey}):
     * {@code TurboPascalLongName.com} и {@code TURBO.COM} — одно и то же имя 8.3, и без
     * приведения к нему {@code writeFiles} молча дописал бы копию.
     *
     * <p>Файлы, совпавшие друг с другом внутри самого списка, тоже попадают в результат:
     * {@code LONGFILE1.TXT} и {@code LONGFILE2.TXT} усекаются до одного {@code LONGFILE.TXT},
     * и без вопроса второй молча получил бы {@code LONGFILE~1.TXT} — то, чего пользователь
     * не выбирал.
     *
     * @param hostFiles  файлы с ПК
     * @param userNumber номер области пользователя CP/M
     * @return имена в форме 8.3, по одному разу, в порядке появления в списке
     */
    public List<String> findNameConflicts(final List<File> hostFiles, final int userNumber) {
        final Set<String> existing = new HashSet<>();
        for (final String name : listFileNames(userNumber)) {
            existing.add(cpmNameKey(name));
        }
        final List<String> conflicts  = new ArrayList<>();
        final Set<String> seenInBatch = new HashSet  <>();
        for (final File hostFile : hostFiles) {
            if ((hostFile == null) || !hostFile.isFile()) {
                continue;
            }
            final String key = cpmNameKey(hostFile.getName());
            if ((existing.contains(key) || !seenInBatch.add(key)) && !conflicts.contains(key)) {
                conflicts.add(key);
            }
        }
        return conflicts;
    }

    /**
     * Сохраняет итоговый образ на диск.
     *
     * @param targetFile файл, куда пишется образ
     * @throws IOException если файл не удаётся записать
     */
    public void saveTo(final File targetFile) throws IOException {
        Files.write(targetFile.toPath(), fImage);
    }

    /**
     * Возвращает итоговый образ целиком — например, чтобы перечитать каталог после записи.
     *
     * @return содержимое образа
     */
    public byte[] getImageData() {
        return fImage.clone();
    }

    /**
     * Возвращает число живых записей каталога: освобождённые записи и хвост чужого кода
     * (у Osborne 1) не считаются.
     *
     * @return число записей каталога, занятых файлами
     */
    public int getUsedDirEntries() {
        final byte[] dirArea = readDirArea();
        final int      limit = liveEntriesLimit(dirArea, fProfile.getDirEntries());
        int used = 0;
        for (int i = 0; i < limit; i++) {
            final int status = dirArea[i * CpmFormat.DIR_ENTRY_SIZE] & 0xFF;
            if (status != CpmFormat.FREE_BYTE) {
                used++;
            }
        }
        return used;
    }

    /**
     * Возвращает число записей каталога этой раскладки — верхняя граница занятости.
     *
     * @return число записей каталога
     */
    public int getDirEntries() {
        return fProfile.getDirEntries();
    }

    /**
     * Возвращает логическую область каталога этого образа: блоки каталога по раскладке
     * профиля, собранные подряд и дополненные байтом «свободно».
     *
     * <p>Нужен вызывающей стороне и проверкам, чтобы найти в каталоге конкретную запись
     * (например, ту, что CP/M только что пометила удалённой), не зная вручную, где он
     * лежит в файле.
     *
     * @return копия байтов области каталога
     */
    public byte[] getDirAreaRaw() {
        return readDirArea();
    }

    /**
     * Возвращает имена файлов указанной области пользователя, которые уже есть в образе
     * (в форме 8.3 без дополняющих пробелов).
     *
     * <p>Нужен вызывающей стороне, чтобы спросить, что делать с совпадающими именами,
     * до того как пакет начнут писать: внутри {@link #writeFiles(List, boolean)} режим
     * один на весь пакет, а файлы приходят с ПК в произвольном порядке.
     *
     * @param userNumber номер области пользователя CP/M
     * @return имена в верхнем регистре, например {@code README.TXT}; экстенты одного файла
     *         дают одно имя
     */
    public Set<String> listFileNames(final int userNumber) {
        final Set<String> names = new HashSet<>();
        final int user = userNumber & CpmFormat.MAX_USER_NUMBER;
        final byte[] dirArea = readDirArea();
        final int limit = liveEntriesLimit(dirArea, fProfile.getDirEntries());
        for (int i = 0; i < limit; i++) {
            final int off    = i * CpmFormat.DIR_ENTRY_SIZE;
            final int status = dirArea[off] & 0xFF;
            if (status != user) {
                continue;
            }
            final StringBuilder name = new StringBuilder(12);
            for (int j = 1; j <= 8; j++) {
                name.append((char) (dirArea[off + j] & 0x7F));
            }
            final String base = name.toString().trim();
            name.setLength(0);
            for (int j = 9; j <= 11; j++) {
                name.append((char) (dirArea[off + j] & 0x7F));
            }
            final String ext = name.toString().trim();
            names.add((ext.isEmpty() ? base : base + "." + ext).toUpperCase(Locale.ROOT));
        }
        return names;
    }

    /**
     * Раскладывает один файл по свободным блокам и переписывает каталог.
     *
     * @param file           файл для записи
     * @param overwrite      true — заменять существующий файл
     * @param writtenInBatch имена, уже записанные в текущем пакете
     * @param dirArea        область каталога, общая на весь пакет
     * @throws IOException если на диске нет места или каталог заполнен
     */
    private void writeFileInternal(final CpmImageReader.CpmFile file,
                                   final boolean overwrite,
                                   final Set<String> writtenInBatch,
                                   final byte[] dirArea) throws IOException {

        // Имя из каталога уже в форме 8.3 и пишется как есть: пересборка обязана сохранять
        // байты записи (в эталонах есть имена со спецсимволами — например, M8250_43.ASM
        // из bstam.img). Чистится по канону CP/M только имя, пришедшее с ПК.
        final String[] nameExt = file.isFromDirectory()
                ? passDirectoryName(file.getName())
                : format83Name     (file.getName());
        final int user = file.getUserNumber() & CpmFormat.MAX_USER_NUMBER ;
        final String batchKey = user + ":" + nameExt[0] + "." + nameExt[1];

        // Разрешаем конфликты имён:
        // Если файл уже лежит в образе И мы его ещё не записывали в этом пакете:
        //   - при overwrite == true освобождаем его экстенты и пишем новую версию на их место
        //   - при overwrite == false подбираем имя с суффиксом ~1, ~2...
        // Если же такое 8.3-имя уже было записано в текущем пакете — всегда подбираем суффикс ~1, ~2...
        FreedFile reused = new FreedFile();
        String name = nameExt[0];
        String ext  = nameExt[1];
        if (writtenInBatch.contains(batchKey)) {
            name = resolveUniqueName(dirArea, user, name, ext);
        } else if     (findFileInDir(dirArea, user, name, ext)) {
            if (overwrite) {
                reused = collectFileSlots(dirArea, user, name, ext);
            } else {
                name   = resolveUniqueName(dirArea, user, name, ext);
            }
        }

        writtenInBatch.add(user + ":" + name + "." + ext);

        final int     totalBlocks  =    fProfile.totalBlocks();
        final boolean[] usedBlocks = new boolean[totalBlocks] ;
        for (int b = 0; b < dirBlocksCount(); b++) {
            usedBlocks[b] = true;
        }
        markUsedBlocksFromDir(dirArea, usedBlocks);

        final byte[] data = file.getData();
        if (data.length > MAX_FILE_SIZE) {
            // Здесь заканчивается адресуемость, а не место на диске: номер экстента в записи
            // каталога шестибитный по S2, и файл длиннее 2048 экстентов не описать вовсе.
            throw new IOException(String.format(
                    "Файл слишком велик для CP/M (более %d байт): %s", MAX_FILE_SIZE, file.getName()));
        }
        final int    totalRecords = (data.length + CpmFormat.RECORD_SIZE   - 1) / CpmFormat.RECORD_SIZE  ;
        final int    blocksNeeded = (data.length + fProfile.getBlockSize() - 1) / fProfile.getBlockSize();
        final boolean is16Bit         = fProfile.is16BitBlockPointers();
        final int     ptrsPerEntry    = is16Bit ? 8 : 16;
        final int     recordsPerEntry = ptrsPerEntry * (fProfile.getBlockSize()  /   CpmFormat.RECORD_SIZE);
        final int     totalExtents    = Math.max(1, (totalRecords + recordsPerEntry - 1) / recordsPerEntry);

        // Каждая запись каталога описывает свой экстент, и экстент начинается на его границе:
        // между блоками одного экстента зазора быть не может. У «Специалиста MX» (блок 2048,
        // 16-битные указатели) экстент — это 8 блоков, поэтому файл из одного блока занимает
        // в записи каталога первое место, а остальные семь остаются нулевыми. Файл, который
        // помещается в один экстент, получает блоки подряд, как их пишет BDOS.
        final int blocksInChain = (totalExtents == 1)
                ? blocksNeeded
                : (((totalExtents - 1) * ptrsPerEntry)
                  + Math.min(ptrsPerEntry, (totalRecords - (totalExtents - 1) * recordsPerEntry
                  + fProfile.getBlockSize() / CpmFormat.RECORD_SIZE - 1) / (fProfile.getBlockSize() / CpmFormat.RECORD_SIZE)));

        // Прежние блоки перезаписываемого файла сняты с указателей до их затирания (см.
        // collectFileSlots) и отдаются первыми: иначе при перезаписи блоками «с хвоста»
        // каждый проход съедал бы новые блоки диска, и файл расползался бы по диску.
        final int[] allocatedBlocks = new int[blocksInChain];
        int found = 0;
        for (final int blk : reused.fBlocks) {
            // Занятость и граница проверяются на случай испорченного каталога: прежде занятый
            // чужим файлом или продублированный в собственных экстентах блок брать нельзя.
            if ((blk >= totalBlocks) || usedBlocks[blk] || (found >= blocksInChain)) {
                continue;
            }
            allocatedBlocks[found++] = blk;
            usedBlocks[blk] = true;
        }
        for (int b = dirBlocksCount(); (b < totalBlocks) && (found < blocksInChain); b++) {
            if (!usedBlocks[b]) {
                allocatedBlocks[found++] = b;
                 usedBlocks[b] = true;
            }
        }
        if (found < blocksInChain) {
            throw new IOException("Недостаточно места на диске для файла: " + file.getName());
        }

        final byte[] blockBuf = new byte[fProfile.getBlockSize()];
        for (int i = 0; i < blocksNeeded; i++) {
            // Хвост последнего блока дополняется байтом 0x1A (конец текста CP/M): так же его
            // заполняет и сама CP/M, записывая файл.
            Arrays.fill(blockBuf, EOF_BYTE);
            final int srcOffset = i * fProfile.getBlockSize();
            final int len       = Math.min(fProfile.getBlockSize(), data.length - srcOffset);
            if (len > 0) {
                System.arraycopy(data, srcOffset, blockBuf, 0, len);
            }
            writeBlock(allocatedBlocks[i], blockBuf);
        }

        // Экстент — это столько записей по 128 байт, сколько блоков перечислено в записи:
        // у «Специалиста MX» (блок 2048, 16-битные указатели) 8 указателей × 16 записей
        // = 128 записей, то есть 16 КБ. Проверено по рабочему диску (tpas.odi): TURBO.COM
        // занимает две записи — EX=0 с rc=128 (первая переполнена на единицу, потому что
        // RC=0 означает 128) и EX=1 с rc=114, каждая со своими восемью блоками. Файл длиннее
        // 128 записей (16 КБ) поэтому и получает несколько записей с EX=0, EX=1, EX=2…
        // Подставлять в EX номер блока нельзя: каталог с такой разметкой BDOS не находит
        // вовсе (DIR показывает «No file»).
        int recordsLeft = totalRecords;
        int blockCursor = 0;

        for (int extIdx = 0; extIdx < totalExtents; extIdx++) {
            // Перезаписываемый файл пишется на свои прежние записи каталога: освобождённая
            // запись в начале каталога иначе осталась бы дырой до самого конца каталога.
            final int freeSlot = (extIdx < reused.fSlots.size()) ? reused.fSlots.get(extIdx) : findFreeDirSlot(dirArea);
            if (freeSlot < 0) {
                throw new IOException("Каталог заполнен (нет свободных записей) для файла: " + file.getName());
            }

            final int off = freeSlot * CpmFormat.DIR_ENTRY_SIZE;
            Arrays.fill(dirArea, off, off + CpmFormat.DIR_ENTRY_SIZE, (byte) 0x00);

            dirArea[off] = (byte) user;
            System.arraycopy(name.getBytes(StandardCharsets.US_ASCII), 0, dirArea, off + 1, 8);
            System.arraycopy( ext.getBytes(StandardCharsets.US_ASCII), 0, dirArea, off + 9, 3);

            if (file.isReadOnly()) {
                dirArea[off + 9] |= (byte) ATTR_READ_ONLY;
            }
            // Системный атрибут ставится там, где его видит этот же читатель: старший бит
            // поля T2 (байт 10). В CP/M 2.2 этот байт — второй символ расширения, и бит
            // там просто взводится: microdos.kdi хранит системный файл как `44 C1 54`
            // («DÁT» вместо «DAT»). Писать нулём в позицию, где расширение кончается
            // пробелом, нельзя: читатель видит этот ноль как конец строки имени.
            if (file.isSystem()) {
                dirArea[off + 10] |= (byte) ATTR_SYSTEM;
            }

            // В записи столько блоков, сколько их нужно описанной части файла, а не столько,
            // сколько осталось от файла целиком: лишние блоки в записи BDOS посчитает частью
            // файла и прочитает его длиннее настоящего.
            final int exm = Math.max(0, (recordsPerEntry / CpmFormat.RECORD_SIZE) - 1);
            final int recordsInThisEntry = Math.min(recordsLeft , recordsPerEntry);
            final int blocksInThisEntry  = Math.min(ptrsPerEntry, blocksNeeded - blockCursor);
            final int logicalExtent = (recordsInThisEntry == 0)
                    ? (extIdx * (exm + 1))
                    : (extIdx * (exm + 1) + ((recordsInThisEntry - 1) / CpmFormat.RECORD_SIZE));
            final int rc = (recordsInThisEntry == 0)
                    ? 0
                    : (((recordsInThisEntry - 1) % CpmFormat.RECORD_SIZE) + 1);

            dirArea[off + 12] = (byte) ( logicalExtent       & EXTENT_MASK_EX);
            dirArea[off + 14] = (byte) ((logicalExtent >> 5) & EXTENT_MASK_S2);
            dirArea[off + 15] = (byte) (rc & 0xFF);

            for (int p = 0; p < blocksInThisEntry; p++) {
                final int blk = allocatedBlocks[blockCursor++];
                if (is16Bit) {
                    dirArea[off + 16 + p * 2]     = (byte)  (blk & 0xFF);
                    dirArea[off + 16 + p * 2 + 1] = (byte) ((blk >> 8) & 0xFF);
                } else {
                    dirArea[off + 16 + p] = (byte) (blk & 0xFF);
                }
            }
            recordsLeft -= recordsInThisEntry;
        }
    }

    private byte[] readDirArea() {
        final byte[] dirArea = CpmFormat.readDirectory(fImage, fProfile);

        final int entries = liveEntriesLimit(dirArea, fProfile.getDirEntries());
        // Всё, что стоит за последней живой записью и уже помечено «свободно», остаётся
        // пометками: это места удалённых файлов. Если же там стоит код пользователя вне 0–15
        // (у Osborne 1 за живыми записями идёт код программы), эти байты не записи каталога,
        // и трогать их нельзя — освобождение такой «записи» записало бы в каталог обрывки кода.
        for (int i = entries; i < fProfile.getDirEntries(); i++) {
            final int status = dirArea[i * CpmFormat.DIR_ENTRY_SIZE] & 0xFF;
            if ((status > CpmFormat.MAX_USER_NUMBER) && (status != CpmFormat.FREE_BYTE)) {
                Arrays.fill(dirArea, i * CpmFormat.DIR_ENTRY_SIZE, dirArea.length, (byte) CpmFormat.FREE_BYTE);
                break;
            }
        }
        return dirArea;
    }

    /**
     * Записывает область каталога в блоки каталога.
     *
     * <p>Блок каталога заполняется байтом {@code 0xE5} целиком, и только потом поверх него
     * копируется логическое содержимое каталога. Так каталог выглядит на системном диске
     * «Специалиста MX»: после последней живой записи до последней записи профиля стоит
     * {@code 0xE5}. Живые записи при этом переносятся целиком, включая те, что CP/M уже
     * пометила удалёнными: {@code $$$.SUB} от {@code SUBMIT.COM} остаётся записью со
     * статусом {@code 0xE5} и прежними ссылками на блоки, как их оставила сама CP/M.
     * Заполнение блока начинается с {@code 0xE5}, поэтому в области каталога не остаётся
     * мусора от прежнего содержимого диска.
     *
     * @param dirArea логическое содержимое области каталога
     */
    private void writeDirArea(final byte[] dirArea) {
        final int dirBlocks = dirBlocksCount();
        final int blockSize = fProfile.getBlockSize();
        int offset = 0;
        for (int b = 0; (b < dirBlocks) && (offset < dirArea.length); b++) {
            final byte[] block = new byte[blockSize];
            Arrays.fill( block, (byte) CpmFormat.FREE_BYTE);
            final int len = Math.min(blockSize, dirArea.length - offset);
            System.arraycopy(dirArea, offset, block, 0, len);
            writeBlock(b, block);
            offset += len;
        }
    }

    /**
     * Возвращает число блоков, занятых каталогом.
     *
     * @return блоки каталога (они же первые блоки диска)
     */
    private int dirBlocksCount() {
        final int dirBytes = fProfile.getDirEntries() * CpmFormat.DIR_ENTRY_SIZE;
        return   (dirBytes + fProfile.getBlockSize () - 1) / fProfile.getBlockSize();
    }

    /**
     * Помечает занятыми блоки, на которые ссылаются живые записи каталога.
     *
     * <p>Записи, помеченные CP/M удалёнными ({@code 0xE5}), блоков не держат: они нечитаемы
     * для BDOS и команд (поиск по имени видит только живые записи), а {@code $$$.SUB} —
     * временный файл SUBMIT.COM, стираемый сразу после отработки. Резервировать место под
     * удалённый файл не нужно — место снова свободно. Записи, освобождённые текущей
     * перезаписью, в этом проходе блоков тоже не несут: их указатели обнуляет
     * {@link #collectFileSlots}.
     *
     * @param dirArea    байты области каталога
     * @param usedBlocks отметки занятости блоков
     */
    private void markUsedBlocksFromDir(final byte[] dirArea, final boolean[] usedBlocks) {
        for (int i = 0; i < fProfile.getDirEntries(); i++) {
            final int off    = i * CpmFormat.DIR_ENTRY_SIZE;
            final int status = dirArea[off] & 0xFF;
            // 0xE5 (удалено) и всё, что вне 0–15 (хвост чужого кода у Osborne 1), живыми
            // записями не считаются. Записи, освобождённые текущей перезаписью, в этом
            // проходе блоков уже не несут: их обнуляет collectFileSlots.
            if (status > CpmFormat.MAX_USER_NUMBER) {
                continue;
            }
            for (final int blk : readEntryBlocks(dirArea, off)) {
                if ((blk > 0) && (blk < usedBlocks.length)) {
                    usedBlocks[blk] = true;
                }
            }
        }
    }

    /**
     * Ищет в каталоге запись с таким именем и кодом пользователя.
     *
     * @param dirArea байты области каталога
     * @param user    код пользователя
     * @param name    имя в форме записи каталога (8 байт с пробелами)
     * @param ext     расширение в форме записи каталога (3 байта с пробелами)
     * @return true — запись найдена
     */
    private boolean findFileInDir(final byte[] dirArea, final int user, final String name, final String ext) {
        for (int i = 0; i < fProfile.getDirEntries(); i++) {
            final int off = i * CpmFormat.DIR_ENTRY_SIZE;
            if (((dirArea[off] & 0xFF) == user) && matchesName(dirArea, off, name, ext)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Освобождает все экстенты файла и возвращает их записи каталога с прежними номерами блоков.
     * Номера снимаются до затирания указателей: после затирания освободившиеся блоки уже
     * не отличить от пустых мест записи.
     *
     * @param dirArea байты области каталога
     * @param user    код пользователя
     * @param name    имя в форме записи каталога
     * @param ext     расширение в форме записи каталога
     * @return освобождённые записи каталога и их блоки
     */
    private FreedFile collectFileSlots(final byte[] dirArea,
                                       final int    user,
                                       final String name,
                                       final String ext ) {

        final FreedFile freed = new FreedFile();
        for (int i = 0; i < fProfile.getDirEntries(); i++) {
            final int off = i * CpmFormat.DIR_ENTRY_SIZE;
            if (((dirArea[off] & 0xFF) == user) && matchesName(dirArea, off, name, ext)) {
                freed.fSlots.add(i);
                for (final int blk : CpmFormat.readBlockPointers(dirArea, off, fProfile.is16BitBlockPointers())) {
                    if (blk > 0) {
                        freed.fBlocks.add(blk);
                    }
                }
                // Стирается байт статуса и ссылки на блоки: запись удалена, её блоки свободны
                // для новой версии этого же файла. Имя оставляется — на дисках «Специалиста MX»
                // снесённые удалением записи ($$$.SUB от SUBMIT.COM) выглядят именно так.
                dirArea[off] = (byte) CpmFormat.FREE_BYTE;
                Arrays.fill(dirArea, off + 16, off + CpmFormat.DIR_ENTRY_SIZE, (byte) 0x00);
            }
        }
        return freed;
    }

    /**
     * Возвращает номера блоков, на которые указывают экстенты в записи каталога.
     *
     * @param dirArea байты области каталога
     * @param off     смещение записи каталога
     * @return номера блоков в порядке указателей
     */
    private int[] readEntryBlocks(final byte[] dirArea, final int off) {
        final boolean is16Bit = fProfile.is16BitBlockPointers();
        final int     ptrs    = is16Bit ? 8 : 16;
        final int[]   blocks  = new int[ptrs];
        for (int p = 0; p < ptrs; p++) {
            blocks[p] = is16Bit
                    ? ((dirArea[off + 16 + p * 2] & 0xFF) | ((dirArea[off + 16 + p * 2 + 1] & 0xFF) << 8))
                    : ( dirArea[off + 16 + p]     & 0xFF);
        }
        return blocks;
    }

    /**
     * Сравнивает имя и расширение в записи каталога с ожидаемыми.
     *
     * @param dirArea байты области каталога
     * @param off     смещение записи каталога
     * @param name    имя в форме записи каталога (8 байт с пробелами)
     * @param ext     расширение в форме записи каталога (3 байта с пробелами)
     * @return true — имена совпадают
     */
    private boolean matchesName(final byte[] dirArea, final int off, final String name, final String ext) {
        final byte[] nBytes = name.getBytes(StandardCharsets.US_ASCII);
        final byte[] eBytes =  ext.getBytes(StandardCharsets.US_ASCII);
        for (int j = 0; j < 8; j++) {
            if ((dirArea[off + 1 + j] & 0x7F) != nBytes[j]) {
                return false;
            }
        }
        for (int j = 0; j < 3; j++) {
            if ((dirArea[off + 9 + j] & 0x7F) != eBytes[j]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Находит свободную запись каталога.
     *
     * <p>Отдаётся первая запись с пометкой {@code 0xE5} от начала каталога — так ищет место
     * сам BDOS при создании файла. Поиск от последней живой записи оставлял бы дыры от
     * удалённых посреди каталога файлов незанятыми, пока не заполнится весь хвост: места
     * в каталоге хватает, а новые записи ложатся всё дальше.
     *
     * @param dirArea байты области каталога
     * @return номер записи или -1, если каталог действительно заполнен
     */
    private int findFreeDirSlot(final byte[] dirArea) {
        final int entries = fProfile.getDirEntries();
        for (int i = 0;  i < entries; i++) {
            if ((dirArea[i * CpmFormat.DIR_ENTRY_SIZE] & 0xFF) == CpmFormat.FREE_BYTE) {
                return   i;
            }
        }
        return -1;
    }

    /**
     * Подбирает свободное имя в форме 8.3 с суффиксом {@code ~N}.
     *
     * @param dirArea         байты области каталога
     * @param user            код пользователя
     * @param basePaddedName  занятое имя в форме записи каталога
     * @param paddedExt       расширение в форме записи каталога
     * @return свободное имя в форме записи каталога
     * @throws IOException если свободное имя подобрать не удалось
     */
    private String resolveUniqueName(final byte[] dirArea,
                                     final int    user   ,
                                     final String basePaddedName,
                                     final String paddedExt) throws IOException {

        final String trimmedBase = basePaddedName.trim();
        for (int index = 1; index <= MAX_UNIQUE_NAME_ATTEMPTS; index++) {
            final String suffix     = "~" + index;
            final int    maxBaseLen = 8   - suffix.length();
            final String prefix     = (trimmedBase.length() > maxBaseLen)
                    ? trimmedBase.substring(0, maxBaseLen)
                    : trimmedBase;

            final String candidate = String.format("%-8s", prefix + suffix);
            if (!findFileInDir(dirArea, user, candidate, paddedExt)) {
                return candidate;
            }
        }
        throw new IOException("Не удалось подобрать уникальное имя CP/M 8.3 для файла: " + trimmedBase);
    }

    /**
     * Записывает блок данных по его номеру из каталога.
     *
     * @param blockIndex номер блока
     * @param blockData  содержимое блока
     */
    private void writeBlock(final int blockIndex, final byte[] blockData) {
        final int recordsPerBlock = fProfile.getBlockSize() / CpmFormat.RECORD_SIZE;
        for (int r = 0; r < recordsPerBlock; r++) {
            final int offset = fLayout.dataOffset(blockIndex, r);
            if ((offset >= 0) && ((offset + CpmFormat.RECORD_SIZE) <= fImage.length)) {
                System.arraycopy(blockData, r * CpmFormat.RECORD_SIZE, fImage, offset, CpmFormat.RECORD_SIZE);
            }
        }
    }

    /**
     * Записи каталога и прежние блоки перезаписываемого файла: на освободившиеся записи пишется
     * новая версия файла, а блоки отдаются ей первыми — иначе каждая перезапись занимала бы
     * новые блоки из начала свободной области, и файл расползался бы по диску.
     */
    private static final class FreedFile {
        private final List<Integer> fSlots  = new ArrayList<>();
        private final List<Integer> fBlocks = new ArrayList<>();
    }
}
