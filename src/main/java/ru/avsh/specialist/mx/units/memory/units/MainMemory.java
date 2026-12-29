package ru.avsh.specialist.mx.units.memory.units;

import ru.avsh.specialist.mx.units.types.MemoryUnit;

import java.util.Arrays;
import java.util.Objects;

/**
 * Адресуемое запоминающее устройство "Оперативная память 'Специалист MX'".
 *
 * @author -=AVSh=-
 */
public final class MainMemory implements MemoryUnit {
    public static final int STORAGE_SIZE  = 0xFFC0;
    public static final int ROM_DISK_SIZE = 0xC000;

    // Минимальное  число страниц памяти: 0 - основная, 1   - RAM-диск (не считая ROM-диск)
    private static final int MIN_NUMBER_PAGES = 2;
    // Максимальное число страниц памяти: 0 - основная, 1-8 - RAM-диск (не считая ROM-диск)
    private static final int MAX_NUMBER_PAGES = 9;

    // Номер ROM-диска для использования в методах getPage()/setPage()
    public static final int ROM_DISK = MAX_NUMBER_PAGES;

    private final byte[] fRAM;
    private final Screen fScreen;
    private final int    fNumberPages;

    // Состояние страницы одним volatile-полем: старшие 32 бита - номер страницы
    // (0..8 - RAM, 9 - ROM-диск), младшие - смещение страницы в массиве
    // (-1 - выбранной страницы RAM-диска не существует). Упаковка даёт чтение
    // состояния одним load и атомарную смену пары страница/смещение одним store
    private volatile long fPageState;

    /**
     * Конструктор.
     *
     * @param numberPages количество страниц памяти (не считая ROM-диск)
     * @param screen      ссылка на объект класса Screen - "Экран 'Специалиста MX'"
     */
    public MainMemory(int numberPages, Screen screen) {
         numberPages = Math.clamp(numberPages, MIN_NUMBER_PAGES, MAX_NUMBER_PAGES);
        fNumberPages = numberPages;
             fScreen = screen;
                fRAM = new byte[STORAGE_SIZE * numberPages + ROM_DISK_SIZE];
          fPageState = pack(0, 0);
    }

    /**
     * Упаковывает состояние страницы в одно 64-битное значение.
     *
     * @param page   номер страницы (0..8 - RAM, 9 - ROM-диск)
     * @param offset смещение страницы в массиве или -1
     *
     * @return упакованное состояние
     */
    private static long pack(final int page, final int offset) {
        return ((long) page << 32) | (offset & 0xFFFF_FFFFL);
    }

    @Override
    public int storageSize() {
        return STORAGE_SIZE;
    }

    @Override
    public int readByte(int address) {
        final long state  = fPageState ;
        final int  offset = (int) state;
        if ((offset >= 0) && (address >= 0) && (address < STORAGE_SIZE)) {
            if (((int) (state >>> 32) < fNumberPages) || (address < ROM_DISK_SIZE)) {
                address += offset;
            }
            return fRAM[address] & 0xFF;
        }
        return -1;
    }

    @Override
    public void writeByte(int address, int value) {
        final long state  = fPageState ;
        final int  offset = (int) state;
        if ((offset >= 0) && (address >= 0) && (address < STORAGE_SIZE)) {
            if (((int) (state >>> 32) < fNumberPages) || (address < ROM_DISK_SIZE)) {
                address += offset;
            }
            fRAM[address] = (byte) value;
        }
    }

    @Override
    public void reset(boolean clear) {
        fPageState = pack(0, 0);
        if (clear) {
            Arrays.fill(fRAM, (byte) 0);
        }
    }

    @Override
    public String toString() {
        return String.format("Информация о памяти:%n" +
                             "Размер  (RAM + RAM-диск + ROM-диск): %.4fКб;%n" +
                             "Страниц (RAM + RAM-диск + ROM-диск): %d;%n"     +
                             "Активная страница памяти: %d",
                fRAM.length / 1024F, fNumberPages + 1, (int) (fPageState >>> 32));
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        MainMemory that = (MainMemory) o;
        return Objects.equals(this.fNumberPages, that.fNumberPages) &&
               Objects.equals(this.fScreen     , that.fScreen     );
    }

    @Override
    public int hashCode() {
        return Objects.hash(fNumberPages, fScreen);
    }

    /**
     * Возвращает номер текущей страницы памяти.
     *
     * @return номер страницы
     */
    public int getPage() {
        return (int) (fPageState >>> 32);
    }

    /**
     * Устанавливает заданную страницу памяти.
     *
     * @param pageNumber от 0-8 - страницы RAM, 9 или больше - страница ROM
     */
    public void setPage(int pageNumber) {
        final int page  ;
        final int offset;
        if (pageNumber < 0) {
            pageNumber = 0;
        }
        if (pageNumber < MAX_NUMBER_PAGES) {
            page   = pageNumber;
            offset = (pageNumber < fNumberPages) ? STORAGE_SIZE * pageNumber : -1;
        } else {
            page   = ROM_DISK; // ROM-диск
            offset = STORAGE_SIZE * fNumberPages;
        }
        fPageState = pack(page, offset);
        // Изображение выводится на экран только из страницы 0
        if (fScreen != null) {
            fScreen.setEnable(page == 0);
        }
    }
}