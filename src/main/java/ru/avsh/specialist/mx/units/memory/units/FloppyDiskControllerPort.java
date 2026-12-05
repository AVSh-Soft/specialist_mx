package ru.avsh.specialist.mx.units.memory.units;

import org.jetbrains.annotations.NotNull;
import ru.avsh.specialist.mx.units.types.MemoryUnit;

import java.util.Objects;

/**
 * Адресуемое устройство "Дополнительные порты контроллера НГМД"
 *
 * @author -=AVSh=-
 */
public final class FloppyDiskControllerPort implements MemoryUnit {
    private static final int STORAGE_SIZE = 4;

    private final FloppyDiskController fFDC;
    private final Screen               fScr;

    /**
     * Конструктор.
     *
     * @param fdc ссылка на объект класса FloppyDiskController - "Контроллер НГМД КР1818ВГ93 (FD1793-02)"
     */
    public FloppyDiskControllerPort(@NotNull FloppyDiskController fdc, Screen scr) {
        fFDC = fdc;
        fScr = scr;
    }

    @Override
    public int storageSize() {
        return STORAGE_SIZE;
    }

    @Override
    public void writeByte(int address, int value) {
        if ((address >= 0) && (address < STORAGE_SIZE)) {
            switch (address) {
                case 0: // Порт синхронизации CPU с контроллером НГМД
                    fFDC.waitDataRequest();
                    break;
                case 1: // Порт переключения плотности дискет
                    fFDC.setSingleDensity((value & 1) != 0);
                    break;
                case 2: // Порт переключения стороны диска
                    fFDC.setSide((value & 1) != 0);
                    break;
                case 3: // Порт переключения дисководов (биты 1-2 - триггеры D2.1/D2.2 доработки)
                    fFDC.driveLatch(value);
                    if (fScr != null) {
                        fScr.setColorChangeEnable((value & 0b100) == 0);
                    }
                    break;
                default:
                    break;
            }
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        FloppyDiskControllerPort that = (FloppyDiskControllerPort) o;
        return Objects.equals(fFDC, that.fFDC);
    }

    @Override
    public int hashCode() {
        return Objects.hash(fFDC);
    }
}