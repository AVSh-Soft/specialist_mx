package ru.avsh.specialist.mx.cpm;

import java.util.Arrays;

/**
 * Словарь формата CP/M 2.2: размеры, служебные байты и примитивные операции над записями каталога.
 *
 * <p>Константы фиксированы стандартом CP/M и потому общие для всего пакета: у читателя, писателя
 * и фабрики раскладок они значат одно и то же, и очередная копия определения «запись каталога —
 * 32 байта» не добавляет ясности, а только создаёт шанс определениям разойтись. Правила разбора
 * полей тоже едины — различаются не они, а то, что вызывающая сторона делает с результатом:
 * читатель терпит чужой хвост за последней живой записью, писатель такой хвост затирает,
 * фабрика по нему оценивает раскладку.
 *
 * @author -=AVSh=-
 */
final class CpmFormat {
    /** Размер логической записи CP/M. */
    static final int RECORD_SIZE     =  128;
    /** Размер записи каталога в байтах. */
    static final int DIR_ENTRY_SIZE  =   32;
    /** Байт «свободно»: с него начинается пустой диск, им же помечены освобождённые записи. */
    static final int FREE_BYTE       = 0xE5;
    /** Код пользователя CP/M — от 0 до 15; всё выше — уже не каталог, а данные. */
    static final int MAX_USER_NUMBER =   15;

    /**
     * Конструктор.
     */
    private CpmFormat() {
        //
    }

    /**
     * Читает 16-битное слово — младший байт первым, как числа CP/M хранятся на диске.
     *
     * @param data байты
     * @param off  смещение слова
     * @return значение от 0 до 65535
     */
    static int word(final byte[] data, final int off) {
        return (data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8);
    }

    /**
     * Проверяет, что поле записи — печатные ASCII-символы: так выглядит имя файла в настоящем
     * каталоге CP/M, дополненное пробелами до длины поля. Старший бит сбрасывается: в имени
     * он несёт атрибут, а не символ (см. разбор {@code T1}/{@code T2} в {@link CpmImageReader}).
     *
     * @param data   байты образа или области каталога
     * @param offset смещение поля
     * @param len    длина поля (8 для имени, 11 для имени с расширением)
     * @return true — все {@code len} байтов печатные
     */
    static boolean isPrintableName(final byte[] data, final int offset, final int len) {
        for (int c = 0; c < len; c++) {
            final int ch = data[offset + c] & 0x7F;
            if ((ch < 0x20) || (ch > 0x7E)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Читает указатели на блоки из записи каталога. Под них отведено 16 байт: либо восемь пар
     * (16-битные номера, младший байт первым), либо шестнадцать одиночных байт.
     *
     * @param data        байты образа или области каталога
     * @param entryOffset смещение записи каталога
     * @param is16Bit     true — номера блоков занимают по два байта
     * @return номера блоков в порядке указателей, включая нулевые места
     */
    static int[] readBlockPointers(final byte[] data, final int entryOffset, final boolean is16Bit) {
        final int[] blocks = new int[is16Bit ? 8 : 16];
        if (is16Bit) {
            for (int p = 0; p < blocks.length; p++) {
                blocks[p] = word(data, entryOffset + 16 + p * 2);
            }
        } else {
            for (int p = 0; p < blocks.length; p++) {
                blocks[p] = data[entryOffset + 16 + p] & 0xFF;
            }
        }
        return blocks;
    }

    /**
     * Собирает область каталога в логическом порядке записей: блоки каталога идут подряд
     * от начала области данных, записи внутри дорожки переставляются таблицей перемежения
     * профиля. Если образ кончается раньше, хвост остаётся пометками «свободно».
     *
     * @param image   байты линейного образа
     * @param profile раскладка образа
     * @return записи каталога подряд, по {@code DIR_ENTRY_SIZE} на запись
     */
    static byte[] readDirectory(final byte[] image, final DiskProfile profile) {
        final int dirEntries = profile.getDirEntries();
        final byte[] dirArea = new byte[dirEntries * DIR_ENTRY_SIZE];
        Arrays.fill(dirArea, (byte) FREE_BYTE);

        final BlockLayout layout = new BlockLayout(profile);
        for (int i = 0; i < dirEntries; i++) {
            final int off = layout.dirEntryOffset(i, DIR_ENTRY_SIZE);
            if ((off < 0) || ((off + DIR_ENTRY_SIZE) > image.length)) {
                break;
            }
            System.arraycopy(image, off, dirArea, i * DIR_ENTRY_SIZE, DIR_ENTRY_SIZE);
        }
        return dirArea;
    }
}
