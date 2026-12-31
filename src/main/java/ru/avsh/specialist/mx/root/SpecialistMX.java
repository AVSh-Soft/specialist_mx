package ru.avsh.specialist.mx.root;

import javafx.scene.control.ButtonType;
import javafx.scene.input.KeyCode;
import javafx.stage.Stage;
import org.ini4j.Wini;
import org.jetbrains.annotations.Nullable;
import ru.avsh.specialist.mx.gui.SpMxApplication;
import ru.avsh.specialist.mx.gui.swing.debugger.DebuggerCPU;
import ru.avsh.specialist.mx.gui.utils.FxSwingDialogLauncher;
import ru.avsh.specialist.mx.units.ClockSpeedGenerator;
import ru.avsh.specialist.mx.units.CpuI8080;
import ru.avsh.specialist.mx.units.CpuZ80;
import ru.avsh.specialist.mx.units.Speaker;
import ru.avsh.specialist.mx.units.memory.MemoryManager;
import ru.avsh.specialist.mx.units.memory.units.*;
import ru.avsh.specialist.mx.units.types.CpuCore;
import ru.avsh.specialist.mx.units.types.CpuDebugCore;
import ru.avsh.specialist.mx.utils.Constants;
import ru.avsh.specialist.mx.utils.FileFinder;

import javax.sound.sampled.LineUnavailableException;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static javafx.scene.control.Alert.AlertType;
import static javafx.scene.control.Alert.AlertType.CONFIRMATION;
import static javafx.scene.control.Alert.AlertType.WARNING;
import static ru.avsh.specialist.mx.gui.utils.AlertUtil.Option.YES_NO_OPTION;
import static ru.avsh.specialist.mx.gui.utils.AlertUtil.*;
import static ru.avsh.specialist.mx.utils.Constants.*;

/**
 * Класс "Компьютер 'Специалист MX'".
 *
 * @author -=AVSh=-
 */
public final class SpecialistMX {
    /** Индексы регистровых пар, общих для I8080 и Z80: BC, DE, HL, AF, SP, PC. */
    private static final int[] COMMON_REG_PAIRS = {0, 2, 4, 6, 8, 9};

    private final Wini   fIni;
    private final String fProductName;

    private final Speaker              fSpc;
    private final Screen               fScr;
    private final CpuI8080             fCpuI8080;
    private final CpuZ80               fCpuZ80  ;
    private final MainMemory           fRAM;
    private final KeyboardPort         fKey;
    private final ClockSpeedGenerator  fGen;
    private final FloppyDiskController fFDC;
    private final MemoryManager        fMemoryManager;

    private final Thread fGenThread;

    private final AtomicBoolean            fIsDebugRun     ;
    private final AtomicReference<Stage  > fPrimaryStageRef;
    private final AtomicReference<CpuCore> fCPU            ;

    private File   fCurRomFile;
    private String fCurMonName;

    /**
     * Конструктор.
     */
    public SpecialistMX() {
        // Создаем объект для работы с ini-файлом настроек
        fIni = getWini();
        // Читаем номер версии эмулятора из внутренних настроек
        fProductName = readProductName();

        // Создаем тактовый генератор с тактовой частотой по умолчанию
        fGen = new ClockSpeedGenerator(ClockSpeedGenerator.CLOCK_SPEED);
        // Создаем диспетчер запоминающих устройств
        fMemoryManager = new MemoryManager();
        // Создаем процессоры. На "Специалисте MX" порты ввода-вывода - это память
        // (обращение к порту N равно обращению к ячейке NN), поэтому оба процессора
        // получают один и тот же диспетчер и для памяти, и для портов
        fCpuI8080 = new CpuI8080(this, fMemoryManager, fMemoryManager);
        fCpuZ80   = new CpuZ80  (this, fMemoryManager, fMemoryManager);
        // Выбираем активный процессор (по умолчанию I8080)
        final CpuCore cpu = isZ80Selected() ? fCpuZ80 : fCpuI8080;
        fCPU = new AtomicReference<>(cpu);
        fCpuI8080.setActive(fCpuI8080.equals(cpu));
        fCpuZ80  .setActive(fCpuZ80  .equals(cpu));
        // Создаем Speaker
        Speaker speaker;
        try {
            speaker = new Speaker(fGen);
        } catch (LineUnavailableException _) {
            speaker = null;
        }
        fSpc = speaker;
        // Создаем запоминающие устройства
        fScr = new Screen              ();
        fRAM = new MainMemory          (NUMBER_PAGES_RAMDISK + 1, fScr); // RAM + RAM-диск (8 страниц) + ROM-диск
        fKey = new KeyboardPort        (fSpc);
        fFDC = new FloppyDiskController(this, fGen);

        final ProgrammableTimer        timer   = new ProgrammableTimer       (fSpc );
        final SimpleMemory             excRAM  = new SimpleMemory            (0x20);
        final ProgrammerPort           prgPort = new ProgrammerPort          (timer);
        final MainMemoryPort           ramPort = new MainMemoryPort          (fRAM );
        final ScreenColorPort          colPort = new ScreenColorPort         (fScr );
        final FloppyDiskControllerPort fdcPort = new FloppyDiskControllerPort(fFDC, fScr);

        // Добавляем тактируемые устройства в тактовый генератор
        fGen.addClockedUnit (fCpuI8080);
        fGen.addClockedUnit (fCpuZ80  );
        fGen.addClockedUnit (timer    );
        // Сообщаем генератору, какой процессор активен (нужно для режима "Пауза")
        fGen.setActiveCpu   (cpu      );
        // Сообщаем генератору, какое устройство его наблюдает
        fGen.addObserverUnit(speaker  );
        // Контроллеру НГМД нужна тактовая частота: по ней считается бюджет ожидания процессора
        fGen.addObserverUnit(fFDC     );
        // Эксперимент: применяем настройку из ini - эмулировать ли время механики головки НГМД
        fFDC.setHeadMechanics(isFdcHeadMechanics());

        // Добавляем устройства памяти в диспетчер устройств памяти
        fMemoryManager.addMemoryUnit(0x0000, fRAM   );
        fMemoryManager.addMemoryUnit(0x9000, fScr   );
        fMemoryManager.addMemoryUnit(0xFFC0, excRAM );
        fMemoryManager.addMemoryUnit(0xFFE0, fKey   );
        fMemoryManager.addMemoryUnit(0xFFE4, prgPort);
        fMemoryManager.addMemoryUnit(0xFFE8, fFDC   );
        fMemoryManager.addMemoryUnit(0xFFEC, timer  );
        fMemoryManager.addMemoryUnit(0xFFF0, fdcPort);
        fMemoryManager.addMemoryUnit(0xFFF8, colPort);
        fMemoryManager.addMemoryUnit(0xFFFC, ramPort);

        fIsDebugRun      = new AtomicBoolean(false);
        fPrimaryStageRef = new AtomicReference<>();

        // Инициализируем переменную под имя текущего MON-файла
        fCurMonName = "";

        // Запускаем тактовый генератор
        fGenThread = new Thread(fGen);
        fGenThread.setDaemon(true);
        fGenThread.start();
        // Запускаем эмулятор
        reset(false, true);
    }

    @Nullable
    private static Wini getWini() {
        Wini ini =  new Wini();
        ini.setFile(new File(INI_FILE));
        try {
            if (ini.getFile().exists()) {
                ini.load (); // читаем настройки
            } else {
                ini.store(); // создаем ini-файл
            }
        } catch (IOException _) {
            ini = null;
        }
        return ini;
    }

    // -=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-
    // Методы для связи между объектами

    /**
     * Запоминает ссылку на главное окно приложения.
     *
     * @param primaryStage ссылка на главное окно
     */
    public void setPrimaryStage(final Stage primaryStage) {
        this.fPrimaryStageRef.getAndSet(primaryStage);
    }

    /**
     * Возвращает ссылку на главное окно приложения.
     *
     * @return ссылка на главное окно
     */
    public Stage getPrimaryStage() {
        return fPrimaryStageRef.get();
    }

    /**
     * Возвращает поток тактового генератора.
     *
     * @return ссылка на поток тактового генератора
     */
    public Thread getGenThread() {
        return fGenThread;
    }

    /**
     * Возвращает ссылку на тактовый генератор.
     *
     * @return ссылка на тактовый генератор
     */
    public ClockSpeedGenerator getGen() {
        return fGen;
    }

    /**
     * Возвращает ссылку на диспетчер запоминающих устройств.
     *
     * @return ссылка на диспетчер запоминающих устройств
     */
    public MemoryManager getMemoryManager() {
        return fMemoryManager;
    }

    /**
     * Возвращает ссылку на активный CPU.
     *
     * @return ссылка на активный CPU
     */
    public CpuCore getCPU() {
        return fCPU.get();
    }

    /**
     * Возвращает активный процессор с отладочной поддержкой.
     * (Метод для вызова из отладчика)
     *
     * @return активный процессор
     */
    public CpuDebugCore getCpuDebugCore() {
        return (CpuDebugCore) fCPU.get();
    }

    /**
     * Показывает, выбран ли в ini-файле процессор Z80.
     * Неизвестное или отсутствующее значение трактуется как выбор I8080.
     *
     * @return true = выбран Z80
     */
    private boolean isZ80Selected() {
        final String cpu = getIni(INI_SECTION_CONFIG, INI_OPTION_CPU, String.class);
        return CPU_Z80.equalsIgnoreCase(cpu);
    }

    /**
     * Показывает, активен ли процессор Z80.
     *
     * @return true = активен Z80, false = активен I8080
     */
    public boolean isZ80() {
        return fCpuZ80.equals(fCPU.get());
    }

    /**
     * Переключает активный процессор.
     * Оба процессора остаются в тактовом генераторе, но команды исполняет только активный.
     * Общие для I8080 и Z80 регистры (AF, BC, DE, HL, SP, PC) переносятся на новый процессор,
     * поэтому переключение на программе, совместимой с обоими процессорами, продолжается с того же места.
     * Регистры, которых нет у I8080 (IX, IY), остаются без изменений.
     * Пока открыт отладчик, переключение не выполняется.
     *
     * @param isZ80 true = сделать активным Z80, false = сделать активным I8080
     * @return true = переключение выполнено (или процессор уже активен)
     */
    public boolean switchCpu(final boolean isZ80) {
        if (fIsDebugRun.get()) {
            return false;
        }
        if (isZ80() == isZ80) {
            return true;
        }
        // Останавливаем эмулятор на время переключения
        pause(true, true);
        try {
            fCpuI8080.setActive(!isZ80);
              fCpuZ80.setActive( isZ80);
            final CpuCore  cpu = isZ80 ? fCpuZ80 : fCpuI8080;
            fCPU.getAndSet(cpu);
            transferCommonRegs(fCpuZ80.equals(cpu) ? fCpuI8080 : fCpuZ80, cpu);
            fGen.setActiveCpu (cpu);
            putIni  (INI_SECTION_CONFIG, INI_OPTION_CPU, isZ80 ? CPU_Z80 : CPU_I8080);
            storeIni();
        } finally {
            pause(false, true);
        }
        return true;
    }

    /**
     * Переносит состояние регистров, общих для I8080 и Z80, с одного процессора на другой.
     * Индексы пар общие для обоих процессоров: 0 - BC, 2 - DE, 4 - HL, 6 - AF, 8 - SP, 9 - PC.
     *
     * @param source исходный процессор
     * @param target процессор, которому передается состояние
     */
    private static void transferCommonRegs(final CpuCore source, final CpuCore target) {
        for (final int pair : COMMON_REG_PAIRS) {
            target.setCommonRegPair(pair, source.getCommonRegPair(pair));
        }
    }

    /**
     * Возвращает ссылку на память.
     *
     * @return ссылка на память
     */
    public MainMemory getRAM() {
        return fRAM;
    }

    /**
     * Возвращает ссылку на экран.
     *
     * @return ссылка на экран
     */
    public Screen getScreen() {
        return fScr;
    }
    // -=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-
    // Делегированные методы
    /**
     * Показывает приостановлен тактовый генератор или нет.
     *
     * @return - true = тактовый генератор приостановлен
     */
    public boolean isPaused() {
        return fGen.isPaused();
    }

    /**
     * Переводит тактовый генератор в режим "Пауза".
     *
     * @param mode true/false = установить/снять режим "Пауза"
     * @param dev  true = устанавливать/снимать режим "Пауза" и для устройств памяти
     */
    public void pause(final boolean mode, final boolean dev) {
        fGen.pause(mode, dev);
    }

    /**
     * Возвращает номер текущей страницы памяти.
     *
     * @return номер страницы
     */
    public int getPage() {
        return fRAM.getPage();
    }

    /**
     * Устанавливает заданную страницу памяти.
     *
     * @param pageNumber от 0-8 - страницы RAM, 9 или больше - страница ROM
     */
    public void setPage(final int pageNumber) {
        fRAM.setPage(pageNumber);
    }

    /**
     * Читает байт по заданному адресу из устройства памяти.
     * Чтение осуществляется из первого встречного устройства типа R/W,
     * остальные устройства игнорируются.
     *
     * @param address заданный адрес
     * @return считанный из устройства памяти байт (байт представлен как int)
     */
    public int readByte(final int address) {
        synchronized (fMemoryManager) {
            return fMemoryManager.readByte(address);
        }
    }

    /**
     * Читает байт по заданному адресу из устройства памяти.
     * Чтение осуществляется из первого встречного устройства типа R/W,
     * остальные устройства игнорируются.
     * (Метод для вызова из отладчика - минимизирует влияние отладчика на работу устройств памяти)
     *
     * @param address заданный адрес
     * @return считанный из устройства памяти байт (байт представлен как int)
     */
    public int debugReadByte(final int address) {
        synchronized (fMemoryManager) {
            return fMemoryManager.debugReadByte(address);
        }
    }

    /**
     * Записывает байт по заданному адресу в устройство/устройства памяти.
     *
     * @param address заданный адрес
     * @param value   записываемый байт (байт представлен как int)
     */
    public void writeByte(final int address, final int value) {
        synchronized (fMemoryManager) {
            fMemoryManager.writeByte(address, value);
        }
    }

    /**
     * Вставляет диск в заданный дисковод.
     *
     * @param fdd  false = "A" / true = "B"
     * @param file файл с образом диска
     * @throws IOException исключение, возникающее при вставке диска
     */
    public void insertDisk(final boolean fdd, final File file) throws IOException {
        fFDC.insertDisk(fdd, file);
    }

    /**
     * Извлекает диск из заданного дисковода.
     *
     * @param fdd false = "A" / true = "B"
     * @throws IOException ошибка сохранения изменённого FDI-образа
     */
    public void ejectDisk(final boolean fdd) throws IOException {
        fFDC.ejectDisk(fdd);
    }

    /**
     * Показывает, эмулируется ли время механики головки НГМД (экспериментальная настройка).
     * Отсутствующее в ini-файле значение трактуется как включённая механика.
     *
     * @return true = время механики эмулируется / false = команды позиционирования и загрузки
     *         головки выполняются без задержек
     */
    public boolean isFdcHeadMechanics() {
        return !Boolean.FALSE.equals(getIni(INI_SECTION_CONFIG, INI_OPTION_FDC_HEAD_MECHANICS, Boolean.class));
    }

    /**
     * Включает или выключает эмуляцию времени механики головки НГМД и запоминает выбор в ini-файле.
     * Настройка действует сразу, без сброса машины; номер дорожки и флаги ошибок от неё не зависят.
     *
     * @param mechanics true = время механики эмулируется / false = не эмулируется
     */
    public void setFdcHeadMechanics(final boolean mechanics) {
        fFDC.setHeadMechanics(mechanics);
        putIni  (INI_SECTION_CONFIG, INI_OPTION_FDC_HEAD_MECHANICS, mechanics);
        storeIni();
    }

    /**
     * Возвращает режим работы клавиатуры.
     *
     * @return false = "Специалист MX" / true = стандартный "Специалист"
     */
    public boolean isKeyboardMode() {
        return fKey.isKeyboardMode();
    }

    /**
     * Устанавливает режим работы клавиатуры.
     *
     * @param keyboardMode false = "Специалист MX" / true = стандартный "Специалист"
     */
    public void setKeyboardMode(final boolean keyboardMode) {
        fKey.setKeyboardMode(keyboardMode);
    }

    /**
     * Очищает клавиатурный буфер.
     */
    public void clearKeyBuffer() {
        fKey.clearKeyBuffer();
    }

    /**
     * Принимает коды клавиш.
     *
     * @param flagKeyPressed true = клавиша нажата, false = клавиша отпущена
     * @param keyCode        код клавиши
     * @return true = событие клавиатуры обработано
     */
    public boolean keyCodeReceiver(final boolean flagKeyPressed, final KeyCode keyCode, final String text) {
        return fKey.keyCodeReceiver(flagKeyPressed, keyCode, text);
    }
    // -=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-

    /**
     * Читает значение из ini-файла.
     *
     * @param sectionName имя секции
     * @param optionName  имя опции
     * @param clazz       класс
     * @param <T>         тип
     * @return полученное значение
     */
    public <T> T getIni(final Object sectionName, final Object optionName, final Class<T> clazz) {
        if (fIni != null) {
            return fIni.get(sectionName, optionName, clazz);
        }
        return null;
    }

    /**
     * Записывает значение в ini-файл.
     *
     * @param sectionName имя секции
     * @param optionName  имя опции
     * @param value       значение
     */
    public void putIni(final String sectionName, final String optionName, final Object value) {
        if (fIni != null) {
            fIni.put(sectionName, optionName, value);
        }
    }

    /**
     * Сохраняет ini-файл на диск.
     */
    public void storeIni() {
        if (fIni != null) {
            try {
                fIni.store();
            } catch (IOException e) {
                showMessageDialog(SpMxApplication.ICON, TITLE_ERROR, null, e.toString(), AlertType.ERROR);
            }
        }
    }

    /**
     * Возвращает наиболее короткий путь к файлу (полный или относительный).
     *
     * @param file файл
     * @return путь
     */
    public String getShortPath(final File file) {
        final String p0 = file.getPath();
        final String p1 = APP_PATH.relativize(file.toPath()).toString();
        return (p0.length() < p1.length()) ? p0 : p1;
    }

    /**
     * Читает название эмулятора и номер его версии из properties-файла.
     *
     * @return название эмулятора и номер его версии
     */
    private String readProductName() {
        String appName = SPMX_NAME;
        String version = "x.x.x.x";

        final Optional<InputStream> optIS = getResourceAsStream(SPMX_PROP_FILE);
        if (optIS.isPresent()) {
            try (InputStreamReader isr = new InputStreamReader(optIS.get(), StandardCharsets.UTF_8)) {
                final Properties property = new Properties();
                property.load(isr);

                appName = property.getProperty("appName"      , appName);
                version = property.getProperty("versionNumber", version);
            } catch (IOException _) {
                //
            }
        }
        return String.format("\"%s\" v%s", appName, version);
    }

    /**
     * Выполняет запуск с заданного адреса.
     *
     * @param address адрес запуска
     */
    private void run(final int address) {
        pause(true, true);
        final CpuDebugCore cpu = getCpuDebugCore();
        cpu.run(address);
        // Проверяем ловушки (стартовые ловушки не отслеживаются в классе CPUi8080)
        if (cpu.debugIsTrap(getPage(), address)) {
            startDebugger();
        } else {
            pause(false, true);
        }
    }

    /**
     * Выполняет сброс компьютера.
     *
     * @param address          адрес запуска
     * @param resetMemoryUnits true = выполняет сброс запоминающих устройств
     */
    private void reset(final int address, final boolean resetMemoryUnits) {
        pause(true, true);
        final CpuDebugCore cpu = getCpuDebugCore();
        cpu.reset(address, resetMemoryUnits);
        // Проверяем ловушки (стартовые ловушки не отслеживаются в классе CPUi8080)
        if (cpu.debugIsTrap(getPage(), address)) {
            startDebugger();
        } else {
            pause(false, true);
        }
    }

    /**
     * Вычисляет контрольную сумму по алгоритму RAMFOS (подпрограмма 0xC82A).
     *
     * @param buf    буфер
     * @param start  начало блока данных в буфере
     * @param length длина блока данных
     * @return контрольная сумма
     */
    private int getChecksum(final byte[] buf, int start, int length) {
        length += start - 1; // вычисляем конец блока в буфере
        if (length < buf.length) {
            int cur;
            int lo = 0;
            int hi = 0;
            do {
                cur = buf[start++] & 0xFF;
                lo += cur;
                if (start <= length) {
                    hi += cur;
                    if (lo  > 0xFF) {
                        lo &= 0xFF;
                        hi++;
                    }
                }
            } while (start <= length);
            return (hi & 0xFF) << 8 | (lo & 0xFF);
        }
        return 0;
    }

    /**
     * Загружает данные с заданным смещением и длиной из файла в память по заданному адресу.
     *
     * @param file     файл
     * @param address  адрес
     * @param offset   смещение в файле (игнорируется если <= 0)
     * @param length   необходимая длина (игнорируется если <= 0)
     * @param checksum контрольная сумма для проверки (проверка игнорируется, если контрольная сумма < 0)
     * @throws IOException исключение
     */
    private void loadFile(final File file, int address, int offset, int length, int checksum) throws IOException {
        if ((address >= 0) && (address <= 0xFFFF)) {
            try (FileInputStream fis = new FileInputStream(file)) {
                final String fileName = "\"".concat(file.getName()).concat("\"");
                if (offset > 0 && fis.skip(offset) != offset) {
                    throw new IOException(String.format("Не удалось выполнить смещение на %d байт(а/ов) в файле: %s", offset, fileName));
                }
                if (length > 0 && fis.available() < length) {
                    throw new IOException(String.format("Невозможно прочитать %d байт(а/ов) из файла: %s", length, fileName));
                }
                if (length <= 0) {
                    length = fis.available();
                }
                if (length + address <= 0x10000) {
                    final byte[] buf = new byte[length];
                    if (fis.read(buf, 0, length) < length) {
                        throw new IOException("Не удалось полностью прочитать файл: ".concat(fileName));
                    }
                    // Проверим контрольную сумму данных
                    if (checksum >= 0) {
                        final int curChecksum = getChecksum(buf, 0, length);
                        if ((curChecksum != checksum) && showConfirmDialog(SpMxApplication.ICON, "Загружать?" ,
                                SpMxApplication.FONT_MONOSPACED,
                                String.format("В файле: %s%n" +
                                              "Рассчитанная контрольная сумма  данных: [%04X]%n"   +
                                              "не равна проверочной контрольной сумме: [%04X]%n%n" +
                                              "Загружать файл?", fileName, curChecksum, checksum)  ,
                                 WARNING, YES_NO_OPTION).isCancelButton()) {
                            throw new IOException("Не прошла проверка контрольной суммы в файле: ".concat(fileName));
                        }
                    }
                    // Перемещаем данные из буфера в память через менеджер устройств памяти
                    if (isPaused()) {
                        for (byte data : buf) {
                            writeByte(address++, data); // Вызываем синхронизированный метод
                        }
                    } else {
                        throw new IOException("Процессор эмулятора не находится в состоянии \"Пауза\" - невозможно загрузить в память файл: ".concat(fileName));
                    }
                } else {
                    throw new IOException("Невозможно загрузить в память файл: ".concat(fileName));
                }
            }
        } else {
            throw new IOException(String.format("Заданный адрес загрузки [%H] находится вне диапазаона возможных адресов [0..0xFFFF] памяти!", address));
        }
    }

    /**
     * Загружает данные с заданным смещением и длиной из файла в память по заданному адресу.
     *
     * @param file            файл
     * @param address         адрес
     * @param offset          смещение в файле (игнорируется если <= 0)
     * @param length          необходимая длина (игнорируется если <= 0)
     * @param checksum        контрольная сумма для проверки (проверка игнорируется, если контрольная сумма < 0)
     * @param exceptionAction действие в случае исключения
     * @throws IOException исключение
     */
    private void loadFile(final File file,
                          final int address,
                          final int offset,
                          final int length,
                          final int checksum,
                          final Consumer<IOException> exceptionAction) throws IOException {
        try {
            loadFile(file, address, offset, length, checksum);
        } catch (IOException e) {
            exceptionAction.accept(e);
            throw e;
        }
    }

    /**
     * Загружает в память OS/BIOS (ROM-файл из ресурсов) эмулятора "Специалист MX".
     *
     * @throws IOException исключение
     */
    private void loadROM() throws IOException {
        // Если ROM-файл прописан в ini-файле и он имеется на диске, то загружаем внешний ROM-файл
        final String romPath = getIni(INI_SECTION_CONFIG, INI_OPTION_ROM_FILE, String.class);
        if ((romPath != null) && !romPath.isEmpty()) {
            final File romFile = new File(romPath);
            if (romFile.exists() && romFile.isFile()) {
                try {
                    loadFile(romFile, 0x0000, 0, 0, -1);
                    // Запоминаем ROM-файл
                    fCurRomFile = romFile;
                    return;
                } catch (IOException _) {
                    // Если были ошибки загрузки внешнего ROM-файла - загружаем встроенный ROM-файл
                }
            }
        }

        // Иначе загружаем встроенный ROM-файл
        fCurRomFile = null;
        final InputStream is = getResourceAsStream(SPMX_ROM_FILE)
                .orElseThrow(() -> new IOException("ROM-файл эмулятора не найден в ресурсах программы!"));

        try (BufferedInputStream bis = new BufferedInputStream(is)) {
            final int length = bis.available();
            if (length < 0x10000) {
                final byte[] buf = new byte[length];
                if (bis.read(buf, 0, length) < length) {
                    throw new IOException("Не удалось полностью прочитать ROM-файл эмулятора из ресурсов!");
                }
                // Перемещаем данные из буфера в память через менеджер устройств памяти
                if (isPaused()) {
                    int address = 0x0000;
                    for (byte data : buf) {
                        writeByte(address++, data); // Вызываем синхронизированный метод
                    }
                } else {
                    throw new IOException("Процессор эмулятора не находится в состоянии \"Пауза\" - невозможно загрузить в память ROM-файл эмулятора!");
                }
            } else {
                throw new IOException("Невозможно загрузить в память ROM-файл эмулятора из ресурсов!");
            }
        }
    }

    /**
     * Сбрасывает компьютер "Специалист MX".
     *
     * @param clearDialog true = выводится диалог очистки памяти
     * @param clear       true = выполняется очистка памяти (перекрывается параметром clearDialog)
     * @return false = сброс не удался
     */
    public boolean reset(boolean clearDialog, boolean clear) {
        try {
            if (clearDialog) {
                final ButtonType btnYes = new ButtonType("Да" );
                final ButtonType btnNo  = new ButtonType("Нет");
                final ButtonType result = showOptionDialog(SpMxApplication.ICON, "Очистить?", null,
                        "При выполнении сброса очистить память?", CONFIRMATION, btnNo, btnYes, btnNo);
                // Если диалог закрыт крестом - отменяем сброс
                if (result.getButtonData().isCancelButton()) {
                    return true;
                }
                clear = btnYes.equals(result);
            }
            // Приостанавливаем компьютер
            pause(true, true);
            // Сбрасываем устройства памяти (с полной очисткой или нет)
            fMemoryManager.reset(clear);
            // Очищаем все ловушки, если выбрана полная очистка
            if (clear) {
                getCpuDebugCore().debugClearTraps();
            }
            // Включаем ROM-диск
            setPage(MainMemory.ROM_DISK);
            // Загружаем BIOS "Специалиста_MX"
            loadROM();
            // Запоминаем имя ROM-файла
            fCurMonName = SPMX_ROM_FILE.toLowerCase();
            // Сбрасываем CPU с адреса 0x0000 (сброс устройств памяти устанавливает страницу памяти 0, что здесь не подходит)
            reset(0x0000, false);
            return true;
        } catch (IOException e) {
            showMessageDialog(SpMxApplication.ICON, TITLE_ERROR, null, e.toString(), AlertType.ERROR);
        }
        return false;
    }

    /**
     * Загружает и запускает ROM-файл.
     *
     * @param file ROM-файл
     * @return false = загрузка не удалась
     */
    public boolean loadFileROM(final File file) {
        // Получаем имя ROM-файла
        final String fileName = file.getName();
        try {
            // Приостанавливаем компьютер
            pause(true, true);
            // Сбрасываем устройства памяти (без полной очистки)
            fMemoryManager.reset(false);
            // Включаем ROM-диск
            setPage(MainMemory.ROM_DISK);
            // Загружаем ROM-файл в страницу ROM-диска (в случае ошибки загрузки выполняем сброс)
            loadFile(file, 0x0000, 0, 0, -1, _ -> reset(false, false));
            // Запоминаем ROM-файл
            fCurRomFile = file;
            // Сбрасываем CPU с адреса 0x0000 (сброс устройств памяти устанавливает страницу памяти 0, что здесь не подходит)
            reset(0x0000, false);
            return true;
        } catch (NumberFormatException | IOException e) {
            showMessageDialog(SpMxApplication.ICON, TITLE_ERROR, null,
                    String.format("Ошибка загрузки ROM-файла: \"%s\"%n%s", fileName, e), AlertType.ERROR);
            return false;
        }
    }

    /**
     * Загружает и запускает MON-файл.
     * Формат MON-файла: "nm_addr.MON" - nm = имя, addr = адрес.
     *
     * @param file MON-файл
     * @return false = загрузка не удалась
     */
    public boolean loadFileMON(final File file) {
        // Получаем имя MON-файла
        final String fileName = file.getName();
        // Проверяем длину имени MON-файла
        if (fileName.length() == 11) {
            try {
                // Получаем адрес из имени MON-файла
                final int address = Integer.parseInt(fileName.substring(3, 7), 16);
                // Приостанавливаем компьютер
                pause(true, true);
                // Запоминаем текущую страницу памяти
                final int curPage = getPage();
                // Включаем основную страницу памяти
                setPage(0);
                // Загружаем MON-файл в основную страницу памяти
                loadFile(file, address, 0, 0, -1, _ -> {
                    // В случае ошибки продолжим выполнять предыдущий код
                    setPage(curPage);
                    pause(false, true);
                });
                // Запоминаем имя MON-файла
                fCurMonName = fileName.toLowerCase();
                // Сбрасываем CPU с заданного адреса
                reset(address, true);
                return true;
            } catch (NumberFormatException | IOException e) {
                showMessageDialog(SpMxApplication.ICON, TITLE_ERROR, null,
                        String.format("Ошибка загрузки MON-файла: \"%s\"%n%s", fileName, e), AlertType.ERROR);
            }
        }
        return false;
    }

    /**
     * Загружает и запускает (если runFlag = true) файл.
     *
     * @param file     файл
     * @param loadAdr  адрес загрузки
     * @param startAdr адрес запуска
     * @param offset   смещение в файле (игнорируется если <= 0)
     * @param length   необходимая длина (игнорируется если <= 0)
     * @param checksum контрольная сумма для проверки (проверка игнорируется, если контрольная сумма < 0)
     * @param runFlag  true = выполнить запуск после загрузки
     * @throws IOException исключение
     */
    private void loadHelper(final File file   ,
                            final int loadAdr ,
                            final int startAdr,
                            final int offset  ,
                            final int length  ,
                            final int checksum,
                            final boolean runFlag) throws IOException {
        // Приостанавливаем компьютер
        pause(true, true);
        // Запоминаем текущую страницу памяти
        final int curPage = getPage();
        // Устанавливаем основную страницу памяти
        setPage(0);
        // Загружаем файл в основную страницу памяти
        loadFile(file, loadAdr, offset, length, checksum, _ -> {
            // В случае ошибки продолжим выполнять предыдущий код
            setPage(curPage);
            pause(false, true);
        });
        if (runFlag) {
            // Если выбрана загрузка с запуском, то устанавливаем цвет по умолчанию
            fScr.setColor(Screen.DEFAULT_COLOR);
            // Устанавливаем режим порта клавиатуры по умолчанию
            fKey.setDefaultMode();
            // Сбрасываем Speaker
            if (fSpc != null) {
                fSpc.reset(true);
            }
            // Запускаем CPU с заданного адреса
            run(startAdr);
        } else {
            // Если выбрана только загрузка, то продолжим выполнять предыдущий код
            setPage(curPage);
            pause(false, true);
        }
    }

    /**
     * Приостанавливает текущий поток на заданное количество миллисекунд.
     *
     * @param millis миллисекунды
     */
    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Загружает и запускает CPU(I80)-файл.
     *
     * @param file CPU-файл
     * @return false = загрузка не удалась
     */
    public boolean loadFileCPU(final File file) {
        try {
            int  loadAdr = 0;
            int startAdr = 0;

            final ButtonType btnRun   = new ButtonType("Загрузить и запустить");
            final ButtonType btnLoad  = new ButtonType("Только загрузить"     );
                  ButtonType selected = btnRun;

            // Читаем CPU-файл
            try (BufferedReader cpuFile = new BufferedReader(new FileReader(file))) {
                String line;
                int index = 0;
                for (; (index <= 2) && ((line = cpuFile.readLine()) != null); index++) {
                    line = line.trim().toLowerCase();
                    switch (index) {
                        // Читаем начальный адрес
                        case 0 -> loadAdr = Integer.parseInt(line, 16);
                        // Читаем стартовый адрес
                        case 1 -> {
                            startAdr = Integer.parseInt(line, 16);
                            // Выводим диалог загрузки
                            selected = showOptionDialog(SpMxApplication.ICON, "Что делать?", SpMxApplication.FONT_MONOSPACED,
                                    String.format("Файл: \"%s\"%n" +
                                            "Адрес  начала: [%04X]%n" +
                                            "Адрес запуска: [%04X]%n", file.getName(), loadAdr, startAdr),
                                    CONFIRMATION, btnRun, btnRun, btnLoad);
                            // Если диалог закрыт крестом - отменяем загрузку
                            if (selected.getButtonData().isCancelButton()) {
                                return false;
                            }
                        }
                        // Проверяем соответствие монитора
                        case 2 -> {
                            if (btnRun.equals(selected) && !line.isEmpty() && !fCurMonName.equals(line)) {
                                final boolean result;
                                if (SPMX_ROM_FILE.toLowerCase().endsWith(line)) {
                                    // Запускаем стандартный BIOS
                                    result = reset(false, false);
                                } else {
                                    // Ищем, загружаем и запускаем необходимый монитор
                                    final FileFinder fileFinder = new FileFinder();
                                    List<File> listFiles = fileFinder.findFiles(file.getParent(), line);
                                    if (!listFiles.isEmpty()) {
                                        result = loadFileMON(listFiles.getFirst());
                                    } else {
                                        listFiles = fileFinder.findFiles(PATH_MON_FILES, line);
                                        if (!listFiles.isEmpty()) {
                                            result = loadFileMON(listFiles.getFirst());
                                        } else {
                                            throw new IOException(String.format(
                                                    "Необходимый для запуска файла: \"%s\" MON-файл: \"%s\" не найден!",
                                                    file.getName(), line));
                                        }
                                    }
                                }
                                if (result) {
                                    final var curClockSpeed = fGen.getClockSpeed();
                                    // Устанавливаем максимальную тактовую частоту
                                    fGen.setClockSpeed(fGen.getPeakClockSpeed());
                                    // Приостановим GUI на 0.5 секунды для инициализации BIOSа/монитора
                                    sleep(500L);
                                    // Устанавливаем текущую тактовую частоту
                                    fGen.setClockSpeed(curClockSpeed);
                                } else {
                                    // Были ошибки при загрузке BIOSа/монитора
                                    return false;
                                }
                            }
                        }
                        default -> {
                            //
                        }
                    }
                }
                // Проверяем корректность CPU-файла
                if (index < 2) {
                    throw new IOException("В CPU-файле отсутствует информация об адресе загрузки или старта!");
                }
            }
            // Выполняем загрузку I80-файла
            loadHelper(new File(file.getPath().substring(0, file.getPath().length() - 3).concat("i80")), loadAdr, startAdr, 0, 0, -1, btnRun.equals(selected));
            return true;
        } catch (NumberFormatException | IOException e) {
            showMessageDialog(SpMxApplication.ICON, TITLE_ERROR, null,
                    String.format("Ошибка загрузки файла: \"%s\"%n%s", file.getName(), e), AlertType.ERROR);
        }
        return false;
    }

    /**
     * Загружает и запускает RKS-файл.
     *
     * @param file RKS-файл
     * @return false = загрузка не удалась
     */
    public boolean loadFileRKS(final File file) {
        final String fileName = "\"".concat(file.getName()).concat("\"");
        try {
            final int begAdr;
            final int endAdr;
            final int length;
            final int checksum;
            // Выделяем буфер под служебные поля RKS-файла
            final byte[] buf = new byte[6];
            // Открываем файл на чтение
            try (FileInputStream fis = new FileInputStream(file)) {
                // Читаем заголовок RKS-файла в буфер
                if (fis.read(buf, 0, 4) < 4) {
                    throw new IOException("Не удалось прочитать заголовок RKS-файла: ".concat(fileName));
                }
                // Получаем адреса начала и конца из заголовка файла, вычисляем длину данных
                begAdr = (buf[0] & 0xFF) | ((buf[1] & 0xFF) << 8);
                endAdr = (buf[2] & 0xFF) | ((buf[3] & 0xFF) << 8);
                if (begAdr > endAdr) {
                    throw new IOException(String.format("Адрес начала: [%04X] > адреса конца: [%04X] в заголовке файла: %s", begAdr, endAdr, fileName));
                }
                length = endAdr - begAdr + 1;
                // Пропускаем блок с данными
                if (fis.skip(length) != length) {
                    throw new IOException(String.format("Не удалось выполнить смещение на %d байт(а/ов) для чтения контрольной суммы в файле: %s", length, fileName));
                }
                // Читаем контрольную сумму из RKS-файла в буфер
                if (fis.read(buf, 4, 2) < 2) {
                    throw new IOException("Не удалось прочитать контрольную сумму из RKS-файла: ".concat(fileName));
                }
                // Получаем контрольную сумму из хвоста файла
                checksum = (buf[4] & 0xFF) | ((buf[5] & 0xFF) << 8);
            }
            // Выводим диалог загрузки
            final ButtonType btnRun   = new ButtonType("Загрузить и запустить");
            final ButtonType btnLoad  = new ButtonType("Только загрузить"     );
            final ButtonType selected = showOptionDialog(SpMxApplication.ICON, "Что делать?", SpMxApplication.FONT_MONOSPACED,
                    String.format("Файл: %s%nАдреса загрузки: [%04X..%04X]%n", fileName, begAdr, endAdr),
                    CONFIRMATION, btnRun, btnRun, btnLoad);
            // Если диалог закрыт крестом - отменяем загрузку
            if (selected.getButtonData().isCancelButton()) {
                return false;
            }
            // Выполняем загрузку RKS-файла
            loadHelper(file, begAdr, begAdr, 4, length, checksum, btnRun.equals(selected));
            return true;
        } catch (IOException e) {
            showMessageDialog(SpMxApplication.ICON, TITLE_ERROR, null,
                    String.format("Ошибка загрузки файла: %s%n%s", fileName, e), AlertType.ERROR);
        }
        return false;
    }

    /**
     * Сохраняет CPU-файл.
     *
     * @param file         CPU-файл
     * @param beginAddress начальный адрес
     * @param endAddress   конечный адрес
     * @param startAddress стартовый адрес
     * @return false = сохранение не удалось
     */
    public boolean saveFileCPU(File file, int beginAddress, int endAddress, int startAddress) {
        // Проверяем корректность переданных параметров
        if ((file   ==   null) ||
            (beginAddress < 0) || (beginAddress > 0xFFFF) ||
            (endAddress   < 0) || (endAddress   > 0xFFFF) ||
            (startAddress < 0) || (startAddress > 0xFFFF)   ) {
            showMessageDialog(SpMxApplication.ICON, TITLE_ERROR, null,
                    "Некоторые параметры переданы неверно - сохранение невозможно!", AlertType.ERROR);
            return false;
        }
        try {
            // Сохраняем текстовый CPU-файл
            try (BufferedWriter cpuFile = new BufferedWriter(new FileWriter(file))) {
                cpuFile.write(Integer.toHexString(beginAddress));
                cpuFile.newLine();
                cpuFile.write(Integer.toHexString(startAddress));
                cpuFile.newLine();
                cpuFile.write(fCurMonName);
                cpuFile.newLine();
                cpuFile.flush  ();
            }
            // Определяем I80-файл
            file = new File(file.getPath().substring(0, file.getPath().length() - 3).concat("i80"));
            // Вычисляем размер данных и формируем буфер
            final int length = endAddress - beginAddress + 1;
            final byte[] buf = new byte[length];
            // Перемещаем данные из памяти в буфер через менеджер устройств памяти
            pause(true , true);
            for (int i = 0; i < length; i++) {
                buf[i] = (byte) debugReadByte(beginAddress++); // Вызываем синхронизированный метод
            }
            pause(false, true);
            // Сохраняем I80-файл
            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write(buf);
            }
            return true;
        } catch (IOException e) {
            showMessageDialog(SpMxApplication.ICON, TITLE_ERROR, null,
                    String.format("Ошибка сохранения файла: \"%s\"%n%s", file.getName(), e), AlertType.ERROR);
        }
        return false;
    }

    /**
     * Сохраняет RKS-файл.
     *
     * @param file         RKS-файл
     * @param beginAddress начальный адрес
     * @param endAddress   конечный адрес
     * @return false = сохранение не удалось
     */
    public boolean saveFileRKS(final File file, int beginAddress, int endAddress) {
        // Проверяем корректность переданных параметров
        if ((file   ==   null) ||
            (beginAddress < 0) || (beginAddress > 0xFFFF) ||
            (endAddress   < 0) || (endAddress   > 0xFFFF)   ) {
            showMessageDialog(SpMxApplication.ICON, TITLE_ERROR, null,
                    "Некоторые параметры переданы неверно - сохранение невозможно!", AlertType.ERROR);
            return false;
        }
        try {
            // Вычисляем размер данных
            final int length = endAddress - beginAddress + 1;
            // Формируем буфер размером на 6 байт больше размера данных (дополнительные байты выделены под данные RKS-файла)
            final byte[] buf = new byte[length + 6];
            // Записываем стартовый и конечный адреса данных
            buf[0] = (byte) ( beginAddress       & 0xFF);
            buf[1] = (byte) ((beginAddress >> 8) & 0xFF);
            buf[2] = (byte) ( endAddress         & 0xFF);
            buf[3] = (byte) ((endAddress   >> 8) & 0xFF);
            // Перемещаем данные из памяти в буфер через менеджер устройств памяти
            pause(true , true);
            for (int i = 4, j = length + i; i < j; i++) {
                // Вызываем синхронизированный метод
                buf[i] = (byte) debugReadByte(beginAddress++);
            }
            pause(false, true);
            // Рассчитаем контрольную сумму данных
            final int checkSum = getChecksum(buf, 4, length);
            buf[length + 4] = (byte) ( checkSum       & 0xFF);
            buf[length + 5] = (byte) ((checkSum >> 8) & 0xFF);
            // Сохраняем RKS-файл
            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write(buf);
            }
            return true;
        } catch (IOException e) {
            showMessageDialog(SpMxApplication.ICON, TITLE_ERROR, null,
                    String.format("Ошибка сохранения файла: \"%s\"%n%s", file.getName(), e), AlertType.ERROR);
        }
        return false;
    }

    /**
     * Запускает отладчик.
     */
    public void startDebugger() {
        if (!fIsDebugRun.get()) {
            // Блокируем возможность одновременного запуска нескольких копий отладчика
            fIsDebugRun.getAndSet(true);
            // Выполняем мгновенный останов всех устройств с остановкой тактового генератора
            pause(true, true);

            // Отладчик написан под Swing
            if (!FxSwingDialogLauncher.showModal(
                    DebuggerCPU.getTitle(this),
                      Constants.getURL  (SPMX_ICON_FILE).orElse(null),
                         getPrimaryStage(),
                    mainFrame -> {
                        try {
                            // Отменяем режим "Пауза" только для CPU
                            fCPU.get().hold(false);
                            // Выводим окно отладчика
                            final DebuggerCPU debug = new DebuggerCPU(mainFrame, this);

                            // После окончания работы - убиваем отладчик
                            debug.getContentPane().removeAll();
                            debug.dispose();
                        } finally {
                            // Запускаем тактовый генератор и устройства памяти
                            pause(false, true);
                            // Разрешаем запускать отладчик
                            fIsDebugRun.getAndSet(false);
                        }
                    })) {

                // Без главного окна отладчик не вывести: отменяем подготовленный останов
                pause(false, true);
                fIsDebugRun.getAndSet(false);
            }
        }
    }

    /**
     * Возвращает название эмулятора и номер его версии.
     *
     * @return название эмулятора и номер его версии
     */
    public String getProductName() {
        return fProductName;
    }

    /**
     * Возвращает имя текущего MON-файла.
     *
     * @return имя текущего MON-файла
     */
    public String getCurMonName() {
        return fCurMonName;
    }

    /**
     * Возвращает текущий ROM-файл.
     *
     * @return текущий ROM-файл (если = null, то используется встроенный ROM-файл).
     */
    public File getCurRomFile() {
        return fCurRomFile;
    }
}