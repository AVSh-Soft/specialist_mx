package ru.avsh.specialist.mx.units.memory.units;

import org.jetbrains.annotations.NotNull;
import ru.avsh.specialist.mx.root.SpecialistMX;
import ru.avsh.specialist.mx.units.ClockSpeedGenerator;
import ru.avsh.specialist.mx.units.types.MemoryUnit;
import ru.avsh.specialist.mx.units.types.ObserverUnit;
import ru.avsh.specialist.mx.utils.FloppyDiskImage;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Адресуемое устройство "Контроллер НГМД КР1818ВГ93 (FD1793-02)".
 *
 * @author -=AVSh=-
 */
public final class FloppyDiskController implements MemoryUnit, ObserverUnit {
    private static final String THREAD_NAME  = "FloppyDiskController"; // Имя потока
    private static final int    STORAGE_SIZE = 4;

    // Константы для формирования индексного импульса
    private static final long REVOLUTION_TIME    = 400_000L; // Время одного оборота диска = 200мс (400_000 тактов) или 300об/мин
    private static final long TIME_WITHOUT_INDEX = 399_000L; // Время одного оборота диска без времени индексного импульса

    // Бюджет ожидания, пока процессор обслужит регистр данных, - миллисекунды ожидания (шаг цикла
    // равен миллисекунде). Значение пересчитывается по смене тактовой частоты (см. update()), поэтому
    // после смены частоты в середине передачи идущая передача подхватывает новое число, а не ждёт по
    // значению, замороженному на момент подачи команды: понизили частоту - процессору нужно столько же
    // тактов на байт, но они длятся дольше.
    // Нижняя граница нужна у верхнего конца шкалы: длительность пачки тает обратно пропорционально
    // частоте, и её округление к целым миллисекундам у потолка диалога дало бы ноль - тогда цикл
    // ожидания не выполнился бы ни разу и байт терялся бы мгновенно. Взяли 8мс: до ~8.8МГц бюджет
    // равен самой пачке (33мс на штатных 2МГц, 17мс на 4МГц), выше ~8.8МГц работает граница. Она же
    // держит минимальный запас на задержку планировщика ОС, пока процессорный поток доберётся до
    // регистра данных: меньше брать нельзя, иначе ложная "Потеря данных" начнётся там, где процессор
    // просто не был запланирован. Если на повышенной частоте появятся ложные потери - границу поднять
    // (32мс = бюджет штатной частоты, при нём ожидание не строже прежнего ни на одной частоте).
    // Попытка считать ожидание в тактах генератора была сделана первой; живой прогон 2026-12-15 её
    // отверг: диски перестали грузиться, потому что такты идут только в плотной части пачки, а
    // процессор подбегает к порту с задержкой планировщика ОС.
    private static final int CPU_WAIT_MILLIS_MIN = 8;

    // Константы под ODI-формат
    private static final int ODI_TRACKS        =   80;
    private static final int ODI_SECTORS       =    5;
    private static final int ODI_SIDES         =    2;
    private static final int ODI_SECTOR_LENGTH = 1024;

    // Длина потока команды "Запись дорожки" в режиме MFM: 250 Кбит/с при 300 об/мин (200 мс на оборот)
    private static final int WRITE_TRACK_LENGTH = 6250;

    // Флаги регистра статуса fRegStatus
    private static final int F_NOT_READY                               = 0b1000_0000;
    private static final int F_WRITE_PROTECT                           = 0b0100_0000;
    private static final int F_HEAD_LOAD_OR_RECORD_TYPE_OR_WRITE_FAULT = 0b0010_0000;
    private static final int F_SEEK_ERROR_OR_RECORD_NOT_FOUND          = 0b0001_0000;
    private static final int F_CRC_ERROR                               = 0b0000_1000;
    private static final int F_TRACK_00_OR_LOST_DATA                   = 0b0000_0100;
    private static final int F_INDEX_OR_DATA_REQUEST                   = 0b0000_0010;
    private static final int F_BUSY                                    = 0b0000_0001;

    // Регистры контроллера НГМД КР1818ВГ93 (FD1793-02)
    private final AtomicInteger fRegStatus ;
    private final AtomicInteger fRegCommand;
    private final AtomicInteger fRegTrack  ;
    private final AtomicInteger fRegSector ;
    private final AtomicInteger fRegData   ;

    // Дополнительные флаги
    private volatile    boolean fPause;
    private final AtomicBoolean fInterrupt;
    private final AtomicBoolean fWasDataRequest;

    // Экспериментальная настройка (пункт меню "Эксперименты"): выключает время механики головки -
    // задержку шага позиционирования и задержку загрузки головки. Позиционируем головку по-прежнему
    // шаг за шагом, поэтому номер дорожки, сигнал TR00 и флаги ошибок от настройки не зависят:
    // команды становятся быстрее, поведение - прежним
    private volatile boolean fHeadMechanics = true;

    // Переменные
    private final Object fMutex;
    private final FloppyDiskDrive fDriveA;
    private final FloppyDiskDrive fDriveB;

    private final SpecialistMX        fSpMX;
    private final ClockSpeedGenerator fGen ;

    // Бюджет ожидания процессора в миллисекундах (см. CPU_WAIT_MILLIS_MIN). Держится готовым числом,
    // а не вычисляется в цикле ожидания: деление длительности пачки на миллион пришлось бы на каждую
    // миллисекунду ожидания каждого байта. Значение обновляется по смене тактовой частоты в update()
    private volatile int fCpuWaitMillis = CPU_WAIT_MILLIS_MIN;

    private volatile boolean         fCurSide ;
    private volatile FloppyDiskDrive fCurDrive;
    // Триггер D3.2 схемы контроллера: вход R посажен на RESET, порт FFF1 бит 0 - выбор одинарной плотности
    private volatile boolean         fSingleDensity;
    // Триггеры D2.1/D2.2 доработки контроллера: строб записи порта FFF3 (D - шина, биты 1 и 2),
    // входы R посажены на RESET, поэтому до записи битов схема ведёт себя как базовая.
    // В модели без мотора оба бита дают один наблюдаемый эффект: снимается связка
    // "выбор стороны 2 => мотор", индексный импульс виден только при опущенной головке
    private volatile boolean fUpgSelectByHead; // D2.1 - активен только привод с загруженной головкой
    private volatile boolean fUpgMotorByHead ; // D2.2 - мотор строго по HLD, без форсирования стороной

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    /**
     * Внутренний класс "Накопитель на гибком магнитном диске".
     */
    private static class FloppyDiskDrive {
        private volatile RandomAccessFile fDisk ; // ODI: прямой доступ к файлу образа
        private volatile FloppyDiskImage  fImage; // FDI: образ целиком в памяти, сохраняется при извлечении
        private volatile boolean          fReadOnly;
        private final    AtomicInteger    fCurTrack = new AtomicInteger();

        /**
         * Извлекает диск из дисковода (закрывает файл с образом диска).
         *
         * @throws IOException ошибка сохранения изменённого FDI-образа
         */
        void ejectDisk() throws IOException {
            // ODI: файл закрывается тихо - данные пишутся в него по ходу команд
            if (fDisk != null) {
                try {
                    fDisk.close();
                } catch (IOException e) {
                    //
                }
                fDisk     = null ;
                fReadOnly = false;
            }
            // FDI: изменённый образ сериализуется только здесь и при закрытии эмулятора
            if (fImage != null) {
                final FloppyDiskImage image = fImage;
                fImage    = null ;
                fReadOnly = false;
                image.saveIfDirty();
            }
        }

        /**
         * Вставляет диск в дисковод (открывает файл с образом диска).
         *
         * @param file файл с образом диска
         * @throws IOException исключение, возникающее при вставке диска
         */
        void insertDisk(File file) throws IOException {
            ejectDisk();
            // Проверка соответствия ODI формату на 800Кб
            if (file.length() == ODI_TRACKS * ODI_SECTORS * ODI_SIDES * ODI_SECTOR_LENGTH) {
                if (file.canWrite()) {
                    fReadOnly = false;
                    fDisk     = new RandomAccessFile(file, "rw");
                } else {
                    fReadOnly = true;
                    fDisk     = new RandomAccessFile(file, "r");
                }
            } else if (FloppyDiskImage.isFdi(file)) {
                // Формат определяется содержимым файла, а не расширением
                fImage    = new FloppyDiskImage(file);
                fReadOnly =   fImage.isReadOnly(    );
            } else {
                throw new IOException(String.format("Образ диска: \"%s\" не является ODI (800Кб) или FDI!", file.getName()));
            }
        }

        /**
         * Возвращает признак готовности дисковода.
         *
         * @return true - дисковод готов.
         */
        boolean isReady() {
            return (fDisk != null) || (fImage != null);
        }

        /**
         * Возвращает признак диска "только чтение".
         *
         * @return true - диск только для чтения.
         */
        boolean isReadOnly() {
            return fReadOnly;
        }

        /**
         * Возвращает ссылку на диск.
         *
         * @return ссылка на диск.
         */
        RandomAccessFile getDisk() {
            return fDisk;
        }

        /**
         * Возвращает ссылку на образ FDI.
         *
         * @return ссылка на образ FDI или null, если вставлен ODI.
         */
        FloppyDiskImage getImage() {
            return fImage;
        }

        /**
         * Возвращает номер текущей дорожки.
         *
         * @return номер текущей дорожки.
         */
        int getCurTrack() {
            return fCurTrack.get();
        }

        /**
         * Увеличивает номер дорожки на 1.
         */
        void incCurTrack() {
            // У FDI механический предел шага больше: программа форматирования может
            // разметить до 84 дорожек, и геометрия образа растёт под неё
            if (fCurTrack.get() < ((fImage != null) ? FloppyDiskImage.MAX_TRACKS - 1 : ODI_TRACKS - 1)) {
                fCurTrack.getAndIncrement();
            }
        }

        /**
         * Уменьшает номер дорожки на 1.
         */
        void decCurTrack() {
            if (fCurTrack.get() > 0) {
                fCurTrack.getAndDecrement();
            }
        }
    }

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    /**
     * Внутренний класс "Ядро контроллера НГМД".
     */
    private class CoreFDC implements Runnable {
        private boolean fDirection;
        private final byte[] fBuf = new byte[ODI_SECTORS * ODI_SECTOR_LENGTH];

        /**
         * Возобновляет работу CPU (только если HOLD для CPU был инициирован в методе waitDataRequest()).
         */
        private void continueCPU() {
            if (fWasDataRequest.getAndSet(false) && (fSpMX != null)) {
                fSpMX.getCPU().hold(false);
            }
        }

        /**
         * Усыпляет на заданное количество миллисекунд с проверкой на прерывание.
         *
         * @param millis миллисекунды
         */
        private void sleep(long millis) {
            synchronized (fMutex) {
                try {
                    do {
                        fMutex.wait(millis);
                    } while (!fInterrupt.get() && fPause);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        /**
         * Ожидает, пока процессор обслужит регистр данных.
         *
         * <p>Бюджет ожидания ({@link #fCpuWaitMillis}) готовится по текущей тактовой частоте и
         * обновляется по её смене, а не вычисляется на момент подачи команды: если частоту сменили в
         * середине передачи, процессору нужно столько же тактов на байт, но они длятся другое время
         * хоста. Прежний замороженный бюджет после понижения частоты оказывался меньше нужного, и
         * контроллер ставил «Потерю данных» посреди передачи.
         *
         * <p>За время одного ожидания байта бюджет имеет право только вырасти: понижение частоты
         * применяется сразу, а повышение - со следующего байта. Иначе поднимают частоту, новое значение
         * оказывается меньше уже отсчитанных миллисекунд, и байт теряется не потому, что процессор к
         * порту не успел (он как раз стоял в ожидании данных), а из-за самой смены частоты. Проверка
         * барьера не спасает: он ниже бюджета штатной частоты.
         *
         * <p>Шаг цикла - миллисекунда; «Пауза», как и раньше, выжидается внутри шага.
         */
        private void waitData() {
            // Бюджет на входе: за время этого ожидания он может вырасти, но не схлопнуться
            final int enteredMillis = fCpuWaitMillis;
            // Ожидаем реакцию CPU
            synchronized (fMutex) {
                try {
                    for (int waited = 0; !fInterrupt.get() && getStatusFlag(F_INDEX_OR_DATA_REQUEST) &&
                            (waited < Math.max(enteredMillis, fCpuWaitMillis)); waited++) {
                        // Возобновляем работу CPU
                        continueCPU();
                        // Ожидаем 1мс (если установлен режим "Пауза", то ожидаем, пока "Пауза" не будет снята)
                        do {
                            fMutex.wait(1L);
                        } while (!fInterrupt.get() && fPause);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        /**
         * Выполняет команды "TYPE I" контроллера НГМД.
         *
         * @param steps заданное количество шагов головки дисковода
         */
        private void emuCmdType1(int steps) {
            // Очищаем флаги "Ошибка в контрольной сумме" и "Массив не найден"
            setStatusFlag(F_CRC_ERROR | F_SEEK_ERROR_OR_RECORD_NOT_FOUND, false);
            // Устанавливаем флаг "Загрузка головки"
            setStatusFlag(F_HEAD_LOAD_OR_RECORD_TYPE_OR_WRITE_FAULT, (fRegCommand.get() & 0b1000) != 0);
            // Если заданное количество шагов не равно 0, начинаем позиционирование головки
            if (steps != 0) {
                int curTrack = fRegTrack.get();

                // Определяем скорость позиционирования головки
                long millis;
                switch (fRegCommand.get() & 0b11) {
                    //case 0:
                    //    millis =  6L;~
                    //    break;~
                    case 1:
                        millis = 12L;
                        break;
                    case 2:
                        millis = 20L;
                        break;
                    case 3:
                        millis = 30L;
                        break;
                    default:
                        millis =  6L;
                        break;
                }
                // Определяем направление позиционирования
                fDirection = steps >= 0;
                // Эмулируем шаги позиционирования головки
                steps = Math.abs(steps);
                for (; !fInterrupt.get() && (steps > 0); steps--) {
                    // Если дисковод подает сигнал TR00, то прекращаем позиционирование головки
                    if (!fDirection && (fCurDrive.getCurTrack() == 0)) {
                        // Обнуляем регистр дорожки
                        fRegTrack.getAndSet(0);
                        break;
                    } else {
                        // Позиционируем головку
                        if (fDirection) {
                            fCurDrive.incCurTrack();
                            curTrack = (curTrack + 1) & 0xFF;
                        } else {
                            fCurDrive.decCurTrack();
                            if (curTrack > 0) {
                                curTrack = (curTrack - 1) & 0xFF;
                            }
                        }
                        // При необходимости изменяем номер дорожки в регистре дорожки
                        if ((fRegCommand.get() & 0b10000) != 0) {
                            fRegTrack.getAndSet(curTrack);
                        }
                        // Эмулируем задержку на перемещение головки
                        if (fHeadMechanics) {
                            sleep(millis);
                        }
                    }
                }
                // Проверяем позиционирование головки с эмуляцией задержки
                if ((fRegCommand.get() & 0b100) != 0) {
                    if (fHeadMechanics) {
                        sleep(30L);
                    }
                    // Устанавливаем флаги "Ошибка в контрольной сумме" и "Массив не найден"
                    setStatusFlag(F_CRC_ERROR | F_SEEK_ERROR_OR_RECORD_NOT_FOUND, !fCurDrive.isReady() || (fRegTrack.get() >= ODI_TRACKS));
                }
            }
        }

        /**
         * Проверяет корректность дорожки, сектора и стороны.
         *
         * @return возвращает true, если обнаружены проблемы.
         */
        private boolean checkTrackSectorSide() {
                      // Проверка дорожки
            return    ( fRegTrack.get() != fCurDrive.getCurTrack())
                      // Проверка сектора
                   || (fRegSector.get() == 0)
                   || (fRegSector.get() > ODI_SECTORS)
                      // Проверка стороны (если это предусмотрено в команде)
                   || (   ( (fRegCommand.get() & 0b10  ) != 0)
                       && (((fRegCommand.get() & 0b1000) == 0) == fCurSide));
        }

        /**
         * Получает позицию в файле-образе диска.
         *
         * @return позиция.
         */
        private long getPos() {
            return ODI_SECTOR_LENGTH * (ODI_SECTORS * (((long) ODI_SIDES * fRegTrack.get()) + (fCurSide ? 1 : 0)) + (fRegSector.get() - 1));
        }

        /**
         * Выполняет команды "TYPE II" контроллера НГМД.
         */
        private void emuCmdType2() {
            int length;
            // Очищаем флаги "Запрос данных", "Потеря данных", "Ошибка в контрольной сумме", "Массив не найден", "Тип адресной метки/Ошибка записи" и "Защита записи"
            setStatusFlag(F_INDEX_OR_DATA_REQUEST | F_TRACK_00_OR_LOST_DATA | F_CRC_ERROR | F_SEEK_ERROR_OR_RECORD_NOT_FOUND | F_HEAD_LOAD_OR_RECORD_TYPE_OR_WRITE_FAULT | F_WRITE_PROTECT, false);
            // Если дисковод не готов - выходим
            if (!fCurDrive.isReady()) {
                return;
            }
            // При одинарной плотности заголовки секторов MFM контроллер не разбирает - секторов на диске нет
            if (fSingleDensity) {
                setStatusFlag(F_SEEK_ERROR_OR_RECORD_NOT_FOUND, true);
                return;
            }
            // Эмулируем задержку загрузки головки
            if (fHeadMechanics && ((fRegCommand.get() & 0b100) != 0)) {
                sleep(30L);
            }
            // FDI обрабатывается собственной веткой: геометрия произвольная, секторы ищутся по заголовкам
            if (fCurDrive.getImage() != null) {
                emuCmdType2Fdi();
                return;
            }
            // Блок "Запись сектор(а/ов)"
            if ((fRegCommand.get() & 0b1110_0000) == 0b1010_0000) {
                // Если диск (файл-образ) только на чтение - устанавливаем флаг "Защита записи" и выходим
                if (fCurDrive.isReadOnly()) {
                    setStatusFlag(F_WRITE_PROTECT, true);
                    return;
                }
                // Проверяем дорожку, сектор и сторону диска
                if (checkTrackSectorSide()) {
                    // В случае ошибки устанавливаем флаг "Массив не найден"
                    setStatusFlag(F_SEEK_ERROR_OR_RECORD_NOT_FOUND, true);
                    return;
                }
                // Вычисляем длину данных: m=1 - цепочка от текущего сектора до последнего на дорожке
                final boolean multi = (fRegCommand.get() & 0b1_0000) != 0;
                length = ODI_SECTOR_LENGTH * (multi ? ((ODI_SECTORS - fRegSector.get()) + 1) : 1);
                // Позиция считается один раз до передачи: в цепочке Рг.Сект меняется, а смещение нужно то,
                // с которого команда началась
                final long pos         = getPos();
                // Читаем данные из регистра данных в буфер
                for (int i = 0; i < length; i++) {
                    // Устанавливаем флаг "Запрос данных"
                    setStatusFlag(F_INDEX_OR_DATA_REQUEST, true);
                    // Ожидаем, когда CPU заполнит регистр данных (время ожидания с учетом особенностей реализации CPU в классе CPUi8080)
                    waitData();
                    // Если было принудительное прерывание
                    if (fInterrupt.get()) {
                        // Записываем последний байт из регистра данных в буфер
                        fBuf[i] = (byte) fRegData.get();
                        // Вычисляем длину удачно переданных в буфер данных
                        length = ((i + 1) / ODI_SECTOR_LENGTH) * ODI_SECTOR_LENGTH;
                        // Записываем удачные данные
                        if (length > 0) {
                            break;
                        }
                        // Иначе выходим
                        return;
                    }
                    // Если CPU не заполнил регистр данных вовремя
                    if (getStatusFlag(F_INDEX_OR_DATA_REQUEST)) {
                        // Устанавливаем флаг "Потеря данных"
                        setStatusFlag(F_TRACK_00_OR_LOST_DATA, true);
                        // Вычисляем длину удачно переданных в буфер данных
                        length = (i / ODI_SECTOR_LENGTH) * ODI_SECTOR_LENGTH;
                        // Записываем удачные данные
                        if (length > 0) {
                            break;
                        }
                        // Иначе выходим
                        return;
                    }
                    // Записываем байт из регистра данных в буфер
                    fBuf[i] = (byte) fRegData.get();
                    // Даташит FD179X (стр.12, ветка m!=1): Рг.Сект увеличивается на единицу после каждого
                    // переданного сектора, поэтому при принудительном прерывании в нём остаётся номер
                    // следующего (непереданного) сектора, а на конце цепочки - номер последнего+1
                    if (multi && (((i + 1) % ODI_SECTOR_LENGTH) == 0)) {
                        fRegSector.getAndSet(fRegSector.get() + 1);
                    }
                }
                // Записываем данные из буфера на диск
                try {
                    fCurDrive.getDisk().seek (pos);
                    fCurDrive.getDisk().write(fBuf, 0, length);
                } catch (IOException e) {
                    // В случае ошибки записи устанавливаем флаги "Ошибка в контрольной сумме" и "Ошибка записи"
                    setStatusFlag(F_CRC_ERROR | F_HEAD_LOAD_OR_RECORD_TYPE_OR_WRITE_FAULT, true);
                    return;
                }
                // Цепочка отработала до конца дорожки: дальше секторов нет, поэтому - "Массив не найден",
                // как в FDI-ветке. При "Потере данных" команда уже завершена (даташит FD179X, стр.12:
                // "INTRQ RESET BUSY SET LOST DATA"), и флаг ошибки сверху добавлять нельзя
                if (multi && !getStatusFlag(F_TRACK_00_OR_LOST_DATA)) {
                    finishChain();
                }
            }
            // Блок "Чтение сектор(а/ов)"
            else if ((fRegCommand.get() & 0b1110_0000) == 0b1000_0000) {
                // Проверяем дорожку, сектор и сторону диска
                if (checkTrackSectorSide()) {
                    // В случае ошибки устанавливаем флаг "Массив не найден"
                    setStatusFlag(F_SEEK_ERROR_OR_RECORD_NOT_FOUND, true);
                    return;
                }
                // Устанавливаем флаг "Тип адресной метки"
                setStatusFlag(F_HEAD_LOAD_OR_RECORD_TYPE_OR_WRITE_FAULT, (fRegCommand.get() & 0b1) != 0);
                // Вычисляем длину данных: m=1 - цепочка от текущего сектора до последнего на дорожке
                final boolean multi = (fRegCommand.get() & 0b1_0000) != 0;
                length = ODI_SECTOR_LENGTH * (multi ? (ODI_SECTORS - fRegSector.get() + 1) : 1);
                // Читаем данные с диска в буфер
                try {
                    fCurDrive.getDisk().seek(getPos());
                    fCurDrive.getDisk().read(fBuf, 0, length);
                } catch (IOException e) {
                    // В случае ошибки чтения устанавливаем флаг "Ошибка в контрольной сумме"
                    setStatusFlag(F_CRC_ERROR, true);
                    return;
                }
                // Выдаем данные из буфера в регистр данных
                for (int i = 0; !fInterrupt.get() && (i < length); i++) {
                    fRegData.getAndSet(fBuf[i] & 0xFF);
                    // Устанавливаем флаг "Запрос данных"
                    setStatusFlag(F_INDEX_OR_DATA_REQUEST, true);
                    // Ожидаем, когда CPU прочитает данные из регистра данных (время ожидания с
                    // учетом особенностей реализации CPU в классе CPUi8080)
                    waitData();
                    // Если CPU не прочитал вовремя данные из регистра данных
                    if (getStatusFlag(F_INDEX_OR_DATA_REQUEST)) {
                        // Устанавливаем флаг "Потеря данных" и выходим
                        setStatusFlag(F_TRACK_00_OR_LOST_DATA, true);
                        return;
                    }
                    // Даташит FD179X (стр.12, ветка m!=1): Рг.Сект увеличивается на единицу после каждого
                    // переданного сектора, поэтому при принудительном прерывании в нём остаётся номер
                    // следующего (непереданного) сектора, а на конце цепочки - номер последнего+1
                    if (multi && (((i + 1) % ODI_SECTOR_LENGTH) == 0)) {
                        fRegSector.getAndSet(fRegSector.get() + 1);
                    }
                }
                // Цепочка отработала до конца дорожки: дальше секторов нет, поэтому - "Массив не найден",
                // как в FDI-ветке. Принудительное прерывание команду завершает без ошибки: finishChain
                // в этом случае не ждёт и флаг не ставит
                if (multi) {
                    finishChain();
                }
            }
        }

        /**
         * Выполняет команды "TYPE III" контроллера НГМД (в рамках формата ODI реальная реализация невозможна).
         */
        private void emuCmdType3() {
            // Очищаем флаги "Запрос данных", "Потеря данных", "Ошибка в контрольной сумме", "Массив не найден", "Тип адресной метки/Ошибка записи" и "Защита записи"
            setStatusFlag(F_INDEX_OR_DATA_REQUEST | F_TRACK_00_OR_LOST_DATA | F_CRC_ERROR | F_SEEK_ERROR_OR_RECORD_NOT_FOUND | F_HEAD_LOAD_OR_RECORD_TYPE_OR_WRITE_FAULT | F_WRITE_PROTECT, false);
            // Если дисковод не готов - выходим
            if (!fCurDrive.isReady()) {
                return;
            }
            // При одинарной плотности заголовки секторов MFM контроллер не разбирает:
            // "Чтение адреса" завершается "Массив не найден", "Запись дорожки" - "Потеря данных"
            // без изменения содержимого дорожки (разметить MFM-дорожку в одинарной плотности
            // моделью образа невозможно)
            if (fSingleDensity) {
                final int cmdType3 = fRegCommand.get() & 0b1111_0000;
                if (cmdType3 == 0b1100_0000) {
                    setStatusFlag(F_SEEK_ERROR_OR_RECORD_NOT_FOUND, true);
                } else if (cmdType3 == 0b1111_0000) {
                    setStatusFlag(F_TRACK_00_OR_LOST_DATA, true);
                }
                return;
            }
            // Эмулируем задержку загрузки головки
            if (fHeadMechanics && ((fRegCommand.get() & 0b100) != 0)) {
                sleep(30L);
            }
            // FDI обрабатывается собственной веткой: настоящие "Чтение адреса" и "Запись дорожки"
            if (fCurDrive.getImage() != null) {
                emuCmdType3Fdi();
                return;
            }
            // Блок "Чтение адреса"
            if ((fRegCommand.get() & 0b1111_0000) == 0b1100_0000) {
                // Проверяем дорожку, сектор и сторону диска
                if (checkTrackSectorSide()) {
                    // В случае ошибки устанавливаем флаг "Массив не найден"
                    setStatusFlag(F_SEEK_ERROR_OR_RECORD_NOT_FOUND, true);
                    return;
                }
                // Устанавливаем флаги ошибок - эмулируем сбой при выполнении команды
                setStatusFlag(F_INDEX_OR_DATA_REQUEST | F_TRACK_00_OR_LOST_DATA | F_CRC_ERROR, true);
            } // Блок "Чтение дорожки"
            else if ((fRegCommand.get() & 0b1111_0000) == 0b1110_0000) {
                // Устанавливаем флаги ошибок - эмулируем сбой при выполнении команды
                setStatusFlag(F_INDEX_OR_DATA_REQUEST | F_TRACK_00_OR_LOST_DATA, true);
            } // Блок "Запись дорожки"
            else if ((fRegCommand.get() & 0b1111_0000) == 0b1111_0000) {
                // Если диск (файл-образ) только на чтение - устанавливаем флаг "Защита записи" и выходим
                if (fCurDrive.isReadOnly()) {
                    setStatusFlag(F_WRITE_PROTECT, true);
                    return;
                }
                // Устанавливаем флаги ошибок - эмулируем сбой при выполнении команды
                setStatusFlag(F_INDEX_OR_DATA_REQUEST | F_TRACK_00_OR_LOST_DATA | F_HEAD_LOAD_OR_RECORD_TYPE_OR_WRITE_FAULT, true);
            }
        }

        /**
         * Ищет сектор на текущей дорожке FDI по регистрам дорожки и сектора.
         *
         * <p>Сектор ищется по байтам C и R из его заголовка, поэтому номера секторов не
         * привязаны к диапазону 1..5, а заголовок C может отличаться от физической дорожки -
         * так работают защиты от копирования. При включённом сравнении сторон дополнительно
         * проверяется байт H заголовка.</p>
         *
         * @param image      образ FDI
         * @param cmpSide    признак сравнения стороны из команды
         * @param sideExpect ожидаемый номер стороны (бит H команды)
         * @return найденный сектор или null.
         */
        private FloppyDiskImage.Sector findSectorFdi(final @NotNull FloppyDiskImage image,
                                                     final boolean cmpSide,
                                                     final int     sideExpect) {

            final FloppyDiskImage.Track track = image.getTrack(fCurDrive.getCurTrack(), fCurSide ? 1 : 0);
            if (track != null) {
                final int regTrack  =  fRegTrack.get() & 0xFF;
                final int regSector = fRegSector.get() & 0xFF;
                for (final FloppyDiskImage.Sector sector : track.sectors) {
                    if (   (sector.cylinder == regTrack )
                        && (sector.number   == regSector)
                        && (!cmpSide || (sector.head == sideExpect))) {
                        return sector;
                    }
                }
            }
            return null;
        }

        /**
         * Ищет очередной сектор многосекторной цепочки с учётом признака "без данных"
         * и типа записи (обычные/удалённые данные).
         *
         * @param image      образ FDI
         * @param cmpSide    признак сравнения стороны из команды
         * @param sideExpect ожидаемый номер стороны (бит H команды)
         * @param delType    тип записи из команды: true - удалённые данные
         * @return найденный сектор или null, если цепочка закончилась.
         */
        private FloppyDiskImage.Sector findNextChainSectorFdi(final @NotNull FloppyDiskImage image,
                                                              final boolean cmpSide   ,
                                                              final int     sideExpect,
                                                              final boolean delType) {

            final FloppyDiskImage.Sector sector = findSectorFdi(image, cmpSide, sideExpect);
            return ((sector != null) && !sector.noData && (delType == sector.deleted)) ? sector : null;
        }

        /**
         * Завершает многосекторную команду (m=1) на конце дорожки, когда очередного сектора уже нет.
         *
         * <p>По даташиту FD179X (стр.11-12) цепочка идёт, пока регистр сектора не превысит число
         * секторов на дорожке, и тогда взводится "Массив не найден"; поиск ID микросхема ведёт
         * в пределах четырёх оборотов (на блок-схеме - пять индексных импульсов). Здесь сознательно
         * один оборот: эмулятор в этом месте быстрее железа, а не медленнее, и программы это не
         * задевает, зато конец цепочки не дорожает до ~0,8с. Оборот нужен и потому, что программа за
         * это время успевает снять команду командой Force Interrupt без ошибки - мгновенный RNF давал
         * бы ложный сбой сразу после последнего сектора цепочки.</p>
         *
         * <p>Используется обеими ветками - и FDI (секторы ищутся по заголовкам), и ODI (номера 1..5
         * фиктивны, ID-записей в формате нет).</p>
         */
        private void finishChain() {
            // Оборот диска - механика (300 об/мин = 200 мс), от частоты процессора не зависит
            for (int millis = 200; !fInterrupt.get() && (millis > 0); millis--) {
                sleep(1L);
            }
            if (!fInterrupt.get()) {
                setStatusFlag(F_SEEK_ERROR_OR_RECORD_NOT_FOUND, true);
            }
        }

        /**
         * Выполняет команды "TYPE II" для образа FDI: чтение и запись секторов через модель дорожки.
         */
        private void emuCmdType2Fdi() {
            final FloppyDiskImage image = fCurDrive.getImage();
            final int cmd               =    fRegCommand.get();
            final boolean write         = ( cmd & 0b0010_0000) != 0;
            final boolean multi         = ( cmd & 0b0001_0000) != 0;
            final boolean cmpSide       = ( cmd & 0b0000_0010) != 0;
            final boolean delType       = ( cmd & 0b0000_0001) != 0;
            final int     sideExpect    = ((cmd & 0b0000_1000) == 0) ? 0 : 1;

            // При включённом сравнении сторон физическая сторона должна совпадать с командованной
            if (cmpSide && (((cmd & 0b0000_1000) == 0) == fCurSide)) {
                setStatusFlag(F_SEEK_ERROR_OR_RECORD_NOT_FOUND, true);
                return;
            }

            // Блок "Запись сектора(ов)"
            if (write) {
                if (image.isReadOnly()) {
                    setStatusFlag(F_WRITE_PROTECT, true);
                    return;
                }
                FloppyDiskImage.Sector sector = findSectorFdi(image, cmpSide, sideExpect);
                while (true) {
                    // Сектор без области данных и несовпадение типа записи (обычные/удалённые данные) дают "Массив не найден"
                    if ((sector == null) || sector.noData || (delType != sector.deleted)) {
                        setStatusFlag(F_SEEK_ERROR_OR_RECORD_NOT_FOUND, true);
                        return;
                    }
                    // Принимаем данные сектора от CPU порциями по байту
                    final byte[] buf = new byte[sector.getSize()];
                    for (int i = 0; i < buf.length; i++) {
                        setStatusFlag(F_INDEX_OR_DATA_REQUEST, true);
                        waitData();
                        if (fInterrupt.get()) {
                            return; // Прервано принудительно - недописанный сектор не сохраняем
                        }
                        if (getStatusFlag(F_INDEX_OR_DATA_REQUEST)) {
                            setStatusFlag(F_TRACK_00_OR_LOST_DATA, true);
                            return;
                        }
                        buf[i] = (byte) fRegData.get();
                    }
                    sector.data  = buf ;
                    sector.crcOk = true; // Записали сами - контрольная сумма корректна
                    image.markDirty();
                    if (!multi) {
                        return;
                    }
                    fRegSector.getAndSet((fRegSector.get() + 1) & 0xFF);
                    sector = findNextChainSectorFdi(image, cmpSide, sideExpect, delType);
                    if (sector != null) {
                        continue;
                    }
                    finishChain();
                    return;
                }
            }
            // Блок "Чтение сектора(ов)"
            else {
                FloppyDiskImage.Sector sector = findSectorFdi(image, cmpSide, sideExpect);
                while (true) {
                    if ((sector == null) || sector.noData || (delType != sector.deleted)) {
                        setStatusFlag(F_SEEK_ERROR_OR_RECORD_NOT_FOUND, true);
                        return;
                    }
                    // Флаг типа записи отражает метку фактически читаемого сектора
                    setStatusFlag(F_HEAD_LOAD_OR_RECORD_TYPE_OR_WRITE_FAULT, sector.deleted);
                    final byte[] data = sector.data;
                    for (final byte item : data) {
                        fRegData.getAndSet(item & 0xFF);
                        setStatusFlag(F_INDEX_OR_DATA_REQUEST, true);
                        waitData();
                        if (fInterrupt.get()) {
                            return;
                        }
                        if (getStatusFlag(F_INDEX_OR_DATA_REQUEST)) {
                            setStatusFlag(F_TRACK_00_OR_LOST_DATA, true);
                            return;
                        }
                    }
                    if (!sector.crcOk) {
                        setStatusFlag(F_CRC_ERROR, true);
                        return;
                    }
                    if (!multi) {
                        return;
                    }
                    fRegSector.getAndSet((fRegSector.get() + 1) & 0xFF);
                    sector = findNextChainSectorFdi(image, cmpSide, sideExpect, delType);
                    if (sector != null) {
                        continue;
                    }
                    finishChain();
                    return;
                }
            }
        }

        /**
         * Выполняет команды "TYPE III" для образа FDI.
         * Чтение дорожки сырым потоком недоступно: в FDI магнитного потока нет - остаётся заглушкой.
         */
        private void emuCmdType3Fdi() {
            switch (fRegCommand.get() & 0b1111_0000) {
                case 0b1100_0000: // "Чтение адреса"
                    emuReadAddressFdi();
                    break;
                case 0b1110_0000: // "Чтение дорожки" - эмулируем сбой, как и для ODI
                    setStatusFlag(F_INDEX_OR_DATA_REQUEST | F_TRACK_00_OR_LOST_DATA, true);
                    break;
                case 0b1111_0000: // "Запись дорожки"
                    emuWriteTrackFdi();
                    break;
                default:
                    break;
            }
        }

        /**
         * Эмулирует команду "Чтение адреса" для FDI: выдаёт шестибайтовые заголовки секторов
         * текущей дорожки по кругу.
         */
        private void emuReadAddressFdi() {
            final FloppyDiskImage       image = fCurDrive.getImage();
            final FloppyDiskImage.Track track = image.getTrack(fCurDrive.getCurTrack(), fCurSide ? 1 : 0);
            if ((track == null) || track.sectors.isEmpty()) {
                // Неформатированная дорожка ведёт себя как на реальной дискете
                setStatusFlag(F_SEEK_ERROR_OR_RECORD_NOT_FOUND, true);
                return;
            }
            final int index = track.readAddrIdx % track.sectors.size();
            track.readAddrIdx = index + 1;
            final FloppyDiskImage.Sector sector = track.sectors.get(index);

            // По наброску ВГ93 байт C из заголовка попадает в регистр сектора
            fRegSector.getAndSet(sector.cylinder);

            // CRC считается от A1 A1 A1 FE C H R N; сектор с испорченной CRC выдаёт нули
            final int crc;
            if (sector.crcOk) {
                final byte[] head8 = {(byte) 0xA1, (byte) 0xA1, (byte) 0xA1, (byte) 0xFE,
                                      (byte) sector.cylinder, (byte) sector.head,
                                      (byte) sector.number  , (byte) sector.sizeCode};
                crc = FloppyDiskImage.crc16(head8, 0, head8.length);
            } else {
                crc = 0;
            }
            final byte[] head6 = {(byte) sector.cylinder,
                                  (byte) sector.head    ,
                                  (byte) sector.number  ,
                                  (byte) sector.sizeCode,
                                  (byte) (crc >> 8), (byte) crc};
            for (final byte item : head6) {
                fRegData.getAndSet(item & 0xFF);
                setStatusFlag(F_INDEX_OR_DATA_REQUEST, true);
                waitData();
                if (fInterrupt.get()) {
                    return;
                }
                if (getStatusFlag(F_INDEX_OR_DATA_REQUEST)) {
                    setStatusFlag(F_TRACK_00_OR_LOST_DATA, true);
                    return;
                }
            }
        }

        /**
         * Эмулирует команду "Запись дорожки" для FDI: принимает поток форматирования от процессора
         * до конца оборота диска и разбирает его в новые секторы дорожки - так геометрия образа
         * меняется на лету любой утилитой форматирования.
         */
        private void emuWriteTrackFdi() {
            final FloppyDiskImage image = fCurDrive.getImage();
            if (image.isReadOnly()) {
                setStatusFlag(F_WRITE_PROTECT, true);
                return;
            }
            final byte[] raw = new byte[WRITE_TRACK_LENGTH];
            int received = 0;
            boolean forceInterrupt = false;
            while (received < WRITE_TRACK_LENGTH) {
                setStatusFlag(F_INDEX_OR_DATA_REQUEST, true);
                waitData();
                if (fInterrupt.get()) {
                    // Реальный ВГ93 при Force Interrupt оставляет на диске всё уже записанное:
                    // штатные утилиты завершают форматирование именно так, а не по индексному импульсу
                    forceInterrupt = true;
                    break;
                }
                if (getStatusFlag(F_INDEX_OR_DATA_REQUEST)) {
                    // Процессор не успел выдать байт: остаток дорожки заполняется нулями, как на реальном ВГ93
                    setStatusFlag(F_TRACK_00_OR_LOST_DATA, true);
                    Arrays.fill(raw, received, WRITE_TRACK_LENGTH, (byte) 0);
                    break;
                }
                raw[received++] = (byte) fRegData.get();
            }
            // Прерывание до первого байта: на диск ничего не легло - прежнее содержимое дорожки остаётся
            if (!forceInterrupt || (received > 0)) {
                // Пустой результат разбора (без единого заголовка) делает дорожку неформатированной
                image.replaceTrack(fCurDrive.getCurTrack(), fCurSide ? 1 : 0, FloppyDiskImage.parseMfmTrack(raw, received));
            }
        }

        @Override
        public void run() {
            // Присваиваем имя потоку
            Thread.currentThread().setName(THREAD_NAME);
            try {
                for (; ; ) {
                    // Ожидаем новую команду
                    synchronized (fMutex) {
                        // Сбрасываем флаг "Прерывание"
                        fInterrupt.getAndSet(false);
                        // Сбрасываем флаг "Занято"
                        setStatusFlag(F_BUSY, false);
                        // Возобновляем работу CPU для исключения зависания
                        continueCPU();
                        // Ожидаем новую команду
                        while (!getStatusFlag(F_BUSY)) {
                            fMutex.wait();
                        }
                    }
                    // Обрабатываем полученную команду
                    switch (fRegCommand.get() >> 4) {
                        case  0: // "Восстановление"
                            fRegData.getAndSet(0);
                            emuCmdType1(-255);
                            break;
                        case  1: // "Поиск"
                            emuCmdType1(fRegData.get() - fRegTrack.get());
                            break;
                        case  2: // "Шаг в предыдущем направлении"
                        case  3:
                            emuCmdType1(fDirection ? 1 : -1);
                            break;
                        case  4: // "Шаг вперед"
                        case  5:
                            emuCmdType1(1);
                            break;
                        case  6: // "Шаг назад"
                        case  7:
                            emuCmdType1(-1);
                            break;
                        case  8: // "Чтение сектора"
                        case  9:
                        case 10: // "Запись сектора"
                        case 11:
                            emuCmdType2();
                            break;
                        case 12: // "Чтение адреса"
                        case 14: // "Чтение дорожки"
                        case 15: // "Запись дорожки"
                            emuCmdType3();
                            break;
                        case 13: // "Принудительное прерывание" (выполнение сюда не доходит, т.к. поток не пробуждается по этой команде)
                            fInterrupt.getAndSet(true);
                            break;
                        default:
                            break;
                    }
                    // Если было прерывание потока - выходим из цикла
                    if (Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    sleep(1L);
                }
            } catch (InterruptedException e) {
                // Restore the interrupted status
                Thread.currentThread().interrupt();
            }
        }
    }

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    /**
     * Конструктор.
     *
     * @param spMX ссылка на главный класс эмулятора
     * @param gen  ссылка на объект класса ClockSpeedGenerator - "Тактовый генератор"
     */
    public FloppyDiskController(SpecialistMX spMX, @NotNull ClockSpeedGenerator gen) {
        // Запоминаем ссылку на главный класс эмулятора
        fSpMX = spMX;
        // Устанавливаем ссылку на тактовый генератор
        fGen  =  gen;

        // Инициализируем объекты
        fRegStatus  = new AtomicInteger();
        fRegCommand = new AtomicInteger();
        fRegTrack   = new AtomicInteger();
        fRegSector  = new AtomicInteger();
        fRegData    = new AtomicInteger();

        fInterrupt      = new AtomicBoolean();
        fWasDataRequest = new AtomicBoolean();

        fMutex  = new Object();
        fDriveA = new FloppyDiskDrive();
        fDriveB = new FloppyDiskDrive();

        fCurDrive = fDriveA;

        // Бюджет ожидания готов до первой команды: иначе первая передача ждала бы по границе, а не по частоте старта
        fCpuWaitMillis = cpuWaitMillis();

        // Запускаем ядро контроллера
        new Thread(new CoreFDC()).start();
    }

    /**
     * Обновляет бюджет ожидания процессора по текущей тактовой частоте.
     *
     * <p>Вызывается тактовым генератором после {@code setClockSpeed()}, поэтому смена частоты - в том
     * числе в середине передачи - доходит до контроллера без деления в цикле ожидания байта.
     */
    @Override
    public void update() {
        fCpuWaitMillis = cpuWaitMillis();
    }

    /**
     * Сколько миллисекунд ждём процессор на один байт при текущей тактовой частоте.
     *
     * <p>Это длительность пачки такт-генератора: она и есть то время, за которое процессор на текущей
     * частоте успевает обслужить байт. Ниже {@link #CPU_WAIT_MILLIS_MIN} не опускается - иначе у потолка
     * частоты округление пачки к миллисекундам дало бы ноль и ожидание байта кончалось бы, не начавшись.
     *
     * @return миллисекунды ожидания
     */
    private int cpuWaitMillis() {
        return Math.max(CPU_WAIT_MILLIS_MIN, (int) Math.round(fGen.getCyclesTime() / 1_000_000.0));
    }

    @Override
    public int storageSize() {
        return STORAGE_SIZE;
    }

    @Override
    public int readByte(int address) {
        if ((address >= 0) && (address < STORAGE_SIZE)) {
            switch (address) {
                case 0: // -> Статус
                    setStatusFlag(F_NOT_READY, !fCurDrive.isReady());
                    // Если были команды "TYPE I" или команда "TYPE IV" "Принудительное прерывание", поданная без установленного флага F_BUSY
                    if (((fRegCommand.get() & 0b1000_0000) == 0) || ((fRegCommand.get() & 0b1111_0000) == 0b1101_0000)) {
                        // Индексный импульс может формироваться только если вращается диск дискеты, т.е.
                        // зависит от работы двигателя дисковода. Бит 3 (0b1000) команды Type I - это флаг
                        // h "загрузка головки", установка которого в схеме контроллера дисковода запускает
                        // двигатель дисковода. Также, двигатель дисковода запускается и при выборе второй
                        // стороны диска. Доработка контроллера дисковода от 96 года (управляется через порт
                        // FFF3 битами 1 и 2), может отключать связь "вторая сторона - мотор", эта доработка
                        // всегда полностью отключается по сбросу.
                        if (!fCurDrive.isReady()) {
                            setStatusFlag(F_INDEX_OR_DATA_REQUEST, true);
                        } else if (((fRegCommand.get() & 0b1000) != 0) || (!fUpgSelectByHead && !fUpgMotorByHead && fCurSide)) {
                            setStatusFlag(F_INDEX_OR_DATA_REQUEST, (fGen.getCyclesCounter() % REVOLUTION_TIME) > TIME_WITHOUT_INDEX);
                        }
                        setStatusFlag(F_TRACK_00_OR_LOST_DATA, fCurDrive.getCurTrack() == 0);
                        setStatusFlag(F_WRITE_PROTECT, fCurDrive.isReadOnly());
                    }
                    return fRegStatus.get();
                case 1: // -> Дорожка
                    return  fRegTrack.get();
                case 2: // -> Сектор
                    return fRegSector.get();
                case 3: // -> Данные
                    int data = fRegData.get();
                    // Если выполняется команда "Чтение сектора" или "Чтение адреса"
                    if ((((fRegCommand.get() & 0b1110_0000) == 0b1000_0000) || ((fRegCommand.get() & 0b1111_0000) == 0b1100_0000))
                            && getStatusFlag(F_BUSY | F_INDEX_OR_DATA_REQUEST)) {
                        // Сбрасываем флаг "Запрос данных"
                        setStatusFlag(F_INDEX_OR_DATA_REQUEST, false);
                        // Заставляем контроллер НГМД выдать новую порцию данных
                        synchronized (fMutex) {
                            if (!fPause) {
                                fMutex.notifyAll();
                            }
                        }
                    }
                    return data;
                default:
                    return -1;
            }
        }
        return -1;
    }

    @Override
    public int debugReadByte(int address) {
        if ((address >= 0) && (address < STORAGE_SIZE)) {
            switch (address) {
                case 0: // -> Статус
                    return fRegStatus.get();
                case 1: // -> Дорожка
                    return  fRegTrack.get();
                case 2: // -> Сектор
                    return fRegSector.get();
                case 3: // -> Данные
                    return   fRegData.get();
                default:
                    return -1;
            }
        }
        return -1;
    }

    @Override
    public void writeByte(int address, int value) {
        if ((address >= 0) && (address < STORAGE_SIZE)) {
            switch (address) {
                case 0: // <- Команда
                    // Если контроллер занят, то обрабатываем только команду "Принудительное прерывание" (прерывание с битами I1 и I0 игнорируем)
                    if (getStatusFlag(F_BUSY)) {
                        if ((value & 0b1111_0011) == 0b1101_0000) {
                            interrupt(false);
                        }
                    } else {
                        // Записываем команду в регистр команд
                        fRegCommand.getAndSet(value);
                        // Команда "Принудительное прерывание" не переводит контроллер в состояние занят
                        if ((value & 0b1111_0000) != 0b1101_0000) {
                            // Устанавливаем флаг "Занято" сразу после подачи команды
                            setStatusFlag(F_BUSY, true);
                            // На всякий случай сбрасываем флаг "Запрос данных/Индексный импульс"
                            setStatusFlag(F_INDEX_OR_DATA_REQUEST, false);
                            // Пробуждаем ядро контроллера НГМД
                            synchronized (fMutex) {
                                fMutex.notifyAll();
                            }
                        }
                    }
                    break;
                case 1: // <- Дорожка
                    fRegTrack.getAndSet(value);
                    break;
                case 2: // <- Сектор
                    fRegSector.getAndSet(value);
                    break;
                case 3: // <- Данные
                    fRegData.getAndSet(value);
                    // Если выполняется команда "Запись сектора" или "Запись дорожки"
                    if ((((fRegCommand.get() & 0b1110_0000) == 0b1010_0000) || ((fRegCommand.get() & 0b1111_0000) == 0b1111_0000))
                            && getStatusFlag(F_BUSY | F_INDEX_OR_DATA_REQUEST)) {
                        // Сбрасываем флаг "Запрос данных"
                        setStatusFlag(F_INDEX_OR_DATA_REQUEST, false);
                        // Заставляем контроллер НГМД принять данные
                        synchronized (fMutex) {
                            if (!fPause) {
                                fMutex.notifyAll();
                            }
                        }
                    }
                    break;
                default:
                    break;
            }
        }
    }

    @Override
    public void reset(boolean clear) {
        // Прерываем текущую команду
        interrupt(true);
        // Устанавливаем строну 0 диска
        fCurSide = false;
        // Выбираем дисковод "A"
        switchFDD(false);
        // Возвращаем двойную плотность записи (вход R триггера D3.2 подключён к сигналу сброса)
        fSingleDensity   = false;
        // Сбрасываем триггеры доработки: входы R D2.1/D2.2 также подключены к сигналу сброса,
        // после него схема работает как базовая
        fUpgSelectByHead = false;
        fUpgMotorByHead  = false;
        // Подаем команду "Восстановление"
        writeByte(0, 0);
    }

    @Override
    public void pause(boolean mode) {
        if (getStatusFlag(F_BUSY) && (fPause != mode)) {
            fPause = mode;
            if (!mode) {
                synchronized (fMutex) {
                    fMutex.notifyAll();
                }
            }
        }
    }

    @Override
    public void close() {
        // При закрытии эмулятора диалог показать некому - ошибка сохранения уходит в журнал
        try {
            ejectDisk(false);
        } catch (IOException e) {
            System.err.println(e.getMessage());
        }
        try {
            ejectDisk(true );
        } catch (IOException e) {
            System.err.println(e.getMessage());
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        FloppyDiskController that = (FloppyDiskController) o;
        return Objects.equals(fSpMX, that.fSpMX) &&
               Objects.equals(fGen , that.fGen );
    }

    @Override
    public int hashCode() {
        return Objects.hash(fSpMX, fGen);
    }

    /**
     * Получает значение определенного флага из регистра статуса контроллера НГМД.
     *
     * @param flag флаг (маска)
     * @return значение флага
     */
    private boolean getStatusFlag(int flag) {
        return (fRegStatus.get() & flag) == flag;
    }

    /**
     * Устанавливает значение определенного флага регистра статуса контроллера НГМД.
     *
     * @param flag  флаг (маска)
     * @param value значение флага
     */
    private void setStatusFlag(int flag, boolean value) {
        int prev;
        int next;
        do {
            prev = fRegStatus.get();
            next = value ? prev | flag : prev & ~flag;
        } while (!fRegStatus.compareAndSet(prev, next));
    }

    /**
     * Прерывает выполнение команды контроллера НГМД.
     *
     * @param wait true = ожидать завершения прерывания в течение 1 секунды
     */
    private void interrupt(boolean wait) {
        // Прерванная команда не оставляет в статусе висящий запрос данных: на реальном ВГ93
        // после принудительного прерывания программа получает чистый статус, а новый байт
        // прерванная передача уже не запросит. Если бит не сбрасывать, любая проверка
        // "контроллер свободен" (BUSY | DRQ == 0) перед следующей командой видит его
        // установленным и уходит в ошибку, не подав команду (так "терялась дискета" у RamSin3)
        setStatusFlag(F_INDEX_OR_DATA_REQUEST, false);
        if (getStatusFlag(F_BUSY)) {
            // Сбрасываем флаг режима "Пауза", т.к. режим "Пауза" не совместим с выполнением прерывания команды контроллера НГМД
            fPause = false;
            // Устанавливаем флаг "Прерывание" для выполнения прерывания команды контроллера НГМД
            fInterrupt.getAndSet(true);
            // Отменяем ожидание контроллера, если оно было
            synchronized (fMutex) {
                fMutex.notifyAll();
            }
            // Ожидаем прерывания максимум 1сек
            if (wait) {
                for (int millis = 1000; getStatusFlag(F_BUSY) && (millis > 0); millis--) {
                    try {
                        Thread.sleep(1L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
    }

    /**
     * Возвращает номер (boolean) текущего дисковода.
     *
     * @return false = "A" / true = "B"
     */
    private boolean isCurFDD() {
        return fCurDrive == fDriveB;
    }

    /**
     * Извлекает диск из заданного дисковода.
     *
     * @param fdd false = "A" / true = "B"
     * @throws IOException ошибка сохранения изменённого FDI-образа
     */
    public void ejectDisk(boolean fdd) throws IOException {
        if (fdd == isCurFDD()) {
            interrupt(true);
        }
        if (fdd) {
            fDriveB.ejectDisk();
        } else {
            fDriveA.ejectDisk();
        }
    }

    /**
     * Вставляет диск в заданный дисковод.
     *
     * @param fdd  false = "A" / true = "B"
     * @param file файл с образом диска
     * @throws IOException исключение, возникающее при вставке диска
     */
    public void insertDisk(boolean fdd, File file) throws IOException {
        if (fdd == isCurFDD()) {
            interrupt(true);
        }
        if (fdd) {
            fDriveB.insertDisk(file);
        } else {
            fDriveA.insertDisk(file);
        }
    }

    /**
     * Переключает дисковод на заданный.
     *
     * @param fdd false = "A" / true = "B"
     */
    void switchFDD(boolean fdd) {
        if (fdd != isCurFDD()) {
            interrupt(true);
            if (fdd) {
                fCurDrive = fDriveB;
            } else {
                fCurDrive = fDriveA;
            }
        }
    }

    /**
     * Обрабатывает запись в порт FFF3: бит 0 выбирает дисковод, биты 1 и 2 защёлкиваются
     * в триггеры D2.1/D2.2 доработки. Все три триггера перезаписываются на каждом стробе,
     * поэтому запись нулей возвращает схему к базовому поведению.
     *
     * @param value байт, записанный в порт FFF3
     */
    void driveLatch(int value) {
                 switchFDD((value & 0b001) != 0);
        fUpgSelectByHead = (value & 0b010) != 0 ;
        fUpgMotorByHead  = (value & 0b100) != 0 ;
    }

    /**
     * Устанавливает сторону диска.
     *
     * @param side false = сторона 0 / true = сторона 1
     */
    void setSide(boolean side) {
        fCurSide = side;
    }

    /**
     * Устанавливает плотность записи (триггер D3.2, порт FFF1).
     *
     * <p>Вход R триггера подключён к сигналу сброса компьютера, поэтому по умолчанию
     * установлена двойная плотность; запись единицы в младшем бите порта включает
     * одинарную. Образы эмулятора хранятся только в MFM, поэтому при одинарной плотности
     * команды чтения/записи секторов и "Чтение адреса" завершаются "Массив не найден",
     * а "Запись дорожки" - "Потеря данных" без изменения содержимого дорожки.</p>
     *
     * @param single false = двойная плотность / true = одинарная плотность
     */
    void setSingleDensity(boolean single) {
        fSingleDensity = single;
    }

    /**
     * Включает или выключает эмуляцию времени механики головки (экспериментальная настройка).
     *
     * <p>Выключенная механика убирает задержку шага позиционирования и задержку загрузки головки:
     * головка перемещается по-прежнему шаг за шагом, поэтому номер дорожки, сигнал TR00 и флаги
     * ошибок не меняются - команды выполняются быстрее. Настройка не влияет на вращение диска
     * (индексный импульс) и на ожидание оборота в конце мультицепочки команд "TYPE II".</p>
     *
     * @param mechanics true = время механики эмулируется (по умолчанию), false = не эмулируется
     */
    public void setHeadMechanics(boolean mechanics) {
        fHeadMechanics = mechanics;
    }

    /**
     * Заставляет CPU ожидать запрос данных от контроллера НГМД.
     */
    void waitDataRequest() {
        // CPU переводим в состояние "Пауза" для команд обмена данными: чтение/запись сектора, чтение адреса, запись дорожки
        final int cmd = fRegCommand.get() & 0b1111_0000;
        if (((     (cmd & 0b1100_0000) ==   0b1000_0000)
                || (cmd                ==   0b1100_0000)
                || (cmd                ==   0b1111_0000))
                && getStatusFlag (F_BUSY)
                && !getStatusFlag(F_INDEX_OR_DATA_REQUEST)) {

            if (fSpMX != null) {
                fSpMX.getCPU().hold(true);
            }
            fWasDataRequest.getAndSet(true);
        }
    }
}