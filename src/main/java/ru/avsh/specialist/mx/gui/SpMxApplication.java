package ru.avsh.specialist.mx.gui;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.event.ActionEvent;
import javafx.event.EventHandler;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.scene.text.Font;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.stage.WindowEvent;
import org.jetbrains.annotations.NotNull;
import ru.avsh.specialist.mx.cpm.CpmImageReader;
import ru.avsh.specialist.mx.cpm.CpmImageWriter;
import ru.avsh.specialist.mx.cpm.DiskProfile;
import ru.avsh.specialist.mx.cpm.DiskProfileFactory;
import ru.avsh.specialist.mx.gui.swing.BlockSaveDialog;
import ru.avsh.specialist.mx.gui.swing.utils.SwingConfig;
import ru.avsh.specialist.mx.gui.utils.FxSwingDialogLauncher;
import ru.avsh.specialist.mx.gui.utils.PixelatedCanvas;
import ru.avsh.specialist.mx.root.SpecialistMX;
import ru.avsh.specialist.mx.units.memory.units.Screen;
import ru.avsh.specialist.mx.utils.Constants;
import ru.avsh.specialist.mx.utils.FileUtils;
import ru.avsh.specialist.mx.utils.FloppyDiskImage;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import static javafx.geometry.Pos.CENTER;
import static javafx.scene.control.Alert.AlertType.*;
import static javafx.stage.WindowEvent.WINDOW_CLOSE_REQUEST;
import static ru.avsh.specialist.mx.gui.utils.AlertUtil.Option.YES_NO_OPTION;
import static ru.avsh.specialist.mx.gui.utils.AlertUtil.*;
import static ru.avsh.specialist.mx.gui.utils.FileChooserUtil.allCaseVariants;
import static ru.avsh.specialist.mx.utils.Constants.*;

/**
 * Класс для формирования главного окна приложения (меню, кнопок обработчики событий).
 *
 * @author -=AVSh=-
 */
public class SpMxApplication extends Application {
    // Инстанс иконки эмулятора "Специалист MX"
    public static final Image ICON           = getResourceAsStream(SPMX_ICON_FILE).map(Image::new).orElse(null);
    // Инстанс шрифта семейства "Monospaced"
    public static final Font FONT_MONOSPACED = Font.font("Monospaced");

    private static final double IMAGE_WIDTH         = Screen.SCREEN_WIDTH ;
    private static final double IMAGE_HEIGHT        = Screen.SCREEN_HEIGHT;
    private static final double IMAGE_DOUBLE_WIDTH  = Screen.SCREEN_WIDTH  * 2.0;
    private static final double IMAGE_DOUBLE_HEIGHT = Screen.SCREEN_HEIGHT * 2.0;
    private static final double IMAGE_TRIPLE_WIDTH  = Screen.SCREEN_WIDTH  * 3.0;
    private static final double IMAGE_TRIPLE_HEIGHT = Screen.SCREEN_HEIGHT * 3.0;

    private static final String INI_OPTION_FORM_WIDTH  = "MainFormWidth" ;
    private static final String INI_OPTION_FORM_HEIGHT = "MainFormHeight";
    private static final String EMPTY    =          "";
    private static final String ROM_PREF =  "[ROM] - ";
    private static final String DISK_A   =   "[A:] - ";
    private static final String DISK_B   =   "[B:] - ";
    private static final String NO_DISK  = "нет диска";

    private static final String ODI_DEFAULT_NAME = "specialist_mx.odi";
    private static final String FDI_DEFAULT_NAME = "specialist_mx.fdi";

    // Размер пустого ODI-образа ("Специалист MX": 80 дорожек x 2 стороны x 5 секторов по 1024)
    private static final int ODI_IMAGE_SIZE = 819_200;

    private static final String FILES_ANY_TEXT =    "Все файлы";
    private static final String FILES_ANY_MASK =        "*.*"  ;
    private static final String FILES_ODI_TEXT = "Файлы: *.odi";
    private static final String FILES_ODI_MASK =        "*.odi";
    private static final String FILES_FDI_TEXT = "Файлы: *.fdi";
    private static final String FILES_FDI_MASK =        "*.fdi";

    // Маски образов дискет для меню дисководов: формат определяется содержимым файла,
    // а не расширением (контроллер различает ODI и FDI по размеру/сигнатуре)
    private static final String   FILES_FDD_TEXT = "Образы дискет: *.odi, *.fdi"   ;
    private static final String[] FILES_FDD_MASK = {FILES_ODI_MASK, FILES_FDI_MASK};

    // Маски образов CP/M для выбора файлов. Расширения подсказывают, где искать образ,
    // но формат по ним не определяется: .img/.dsk/.odi — сырые посекторные дампы, и то же
    // расширение носят образы чужих ОС. Отбор всё равно делает DiskProfileFactory.
    private static final String   FILES_CPM_TEXT = "Образы CP/M: *.odi, *.kdi, *.img, *.dsk"  ;
    private static final String[] FILES_CPM_MASK = {FILES_ODI_MASK, "*.kdi", "*.img", "*.dsk"};

    private final SpecialistMX fSpMX;

    // Файлы образов, вставленных в дисководы "A" и "B": нужны, чтобы не писать в образ
    // из-под открытого FloppyDiskController (он держит свой RandomAccessFile).
    private File fDiskAFile;
    private File fDiskBFile;

    // Нода экрана машины: её таймер перерисовки останавливается в stop()
    private PixelatedCanvas fScreenCanvas;

    /**
     * Конструктор.
     */
    public SpMxApplication() {
        this.fSpMX = new SpecialistMX();
    }

    /**
     * Записывает в файл "error.log" ошибку, если таковая имелась при закрытии эмулятора.
     *
     * @param e исключение
     */
    private static void writeErrorLog(final Exception e) {
        try (final var pw = new PrintWriter(Files.newBufferedWriter(APP_PATH.resolve("error.log"),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND))) {

            pw.println("=== " + LocalDateTime.now(ZoneId.systemDefault()) + " ===");
            e.printStackTrace(pw);

        } catch (Exception _) {
            // Ошибка записи лога не должна мешать завершению программы
        }
    }

    @Override
    public void start(  Stage primaryStage) {
        fSpMX.setPrimaryStage(primaryStage);

        primaryStage.getIcons().add(ICON);
        setTitle(  primaryStage,   EMPTY);

        final      MenuItem     openItem = new MenuItem("Открыть…");

        final CheckMenuItem      romItem = new CheckMenuItem(ROM_PREF);
        final CheckMenuItem    diskAItem = new CheckMenuItem(DISK_A.concat(NO_DISK));
        final CheckMenuItem    diskBItem = new CheckMenuItem(DISK_B.concat(NO_DISK));

        final      MenuItem blankOdiItem = new MenuItem("Создать пустой образ odi…");
        final      MenuItem blankFdiItem = new MenuItem("Создать пустой образ fdi…");
        final      MenuItem     saveItem = new MenuItem("Сохранить блок…");
        final      MenuItem    resetItem = new MenuItem("Сбросить");
        final      MenuItem     exitItem = new MenuItem("Выход"   );
        final      MenuItem     convItem = new MenuItem("Конвертировать образ CP/M…"     );
        final      MenuItem    blankItem = new MenuItem("Создать загрузочный образ CP/M…");
        final      MenuItem     addItem  = new MenuItem("Добавить файлы в образ CP/M…"   );

        final      Menu          cpmMenu = new Menu("Образы CP/M"  , null,     convItem,    blankItem, addItem);
        final      Menu  blankImagesMenu = new Menu("Пустые образы", null, blankOdiItem, blankFdiItem);
        final      Menu         fileMenu = new Menu("Файл", null,
                                                  openItem,
                new SeparatorMenuItem(),           romItem,
                new SeparatorMenuItem(),         diskAItem, diskBItem,
                new SeparatorMenuItem(),   blankImagesMenu,   cpmMenu,
                new SeparatorMenuItem(),          saveItem,
                new SeparatorMenuItem(),         resetItem,
                new SeparatorMenuItem(),          exitItem);

        final      MenuItem          infoItem = new      MenuItem("Состояние CPU/RAM");
        final      MenuItem         debugItem = new      MenuItem("Запуск отладчика" );

        final CheckMenuItem        size11Item = new CheckMenuItem("Размер 1:1");
        final CheckMenuItem        size21Item = new CheckMenuItem("Размер 2:1");
        final CheckMenuItem        size31Item = new CheckMenuItem("Размер 3:1");

        final RadioMenuItem        modeMXItem = new RadioMenuItem("Клавиатура \"".concat(SPMX_NAME).concat("\""));
        final RadioMenuItem        modeSTItem = new RadioMenuItem("Клавиатура \"Специалист\"");

        final RadioMenuItem      cpuI8080Item = new RadioMenuItem("Intel 8080A (КР580ВМ80А)");
        final RadioMenuItem        cpuZ80Item = new RadioMenuItem("Zilog Z80" );
        final          Menu           cpuMenu = new          Menu("Процессор (CPU)", null, cpuI8080Item, cpuZ80Item);

        final      MenuItem  cpuFrequencyItem = new      MenuItem("Установка тактовой частота CPU");

        final CheckMenuItem  fdcMechanicsItem = new CheckMenuItem("Реальная механика головок НГМД");
        final          Menu           expMenu = new          Menu("Экспериментальное", null, fdcMechanicsItem);

        final          Menu        miscelMenu = new          Menu("Разное" , null,
                infoItem,  debugItem,
                new SeparatorMenuItem(), size11Item,       size21Item, size31Item,
                new SeparatorMenuItem(), modeMXItem,       modeSTItem,
                new SeparatorMenuItem(),    cpuMenu, cpuFrequencyItem,
                new SeparatorMenuItem(),    expMenu);

        final ToggleGroup group = new ToggleGroup();
        modeMXItem.setToggleGroup(group);
        modeSTItem.setToggleGroup(group);
        modeMXItem.setSelected(!fSpMX.isKeyboardMode());
        modeSTItem.setSelected( fSpMX.isKeyboardMode());

        final ToggleGroup cpuGroup = new ToggleGroup();
        cpuI8080Item.setToggleGroup(cpuGroup);
        cpuZ80Item  .setToggleGroup(cpuGroup);
        cpuI8080Item.setSelected(!fSpMX.isZ80());
        cpuZ80Item  .setSelected( fSpMX.isZ80());

        // -= Экспериментальные настройки: время механики головки НГМД =-
        fdcMechanicsItem.setSelected(fSpMX.isFdcHeadMechanics());

        final MenuItem aboutItem = new MenuItem("О программе...");
        final Menu     aboutMenu = new Menu    ("О программе", null, aboutItem);

        final MenuBar menuBar = new MenuBar(fileMenu, miscelMenu, aboutMenu);

        final PixelatedCanvas imageView = new PixelatedCanvas(fSpMX.getScreen());
        fScreenCanvas = imageView;
        // Размеры — до создания сцены: иначе окно на show() считается без экрана
        // (канва 0x0), и от этого размера меряются минимумы и дельты хромов.
        // На Java 8 pref-размер незаметно давал сам ImageView с загруженной картинкой.
        imageView.setWidth (IMAGE_WIDTH );
        imageView.setHeight(IMAGE_HEIGHT);

        final Button   openBtn = new Button("Открыть"  );
        final Button   saveBtn = new Button("Сохранить");
        final Button  resetBtn = new Button("Сбросить" );
        final Button  debugBtn = new Button("Отладчик" );
        final HBox   buttonBox = new HBox();
        buttonBox.setSpacing(5.0);
        buttonBox.setAlignment(CENTER);
        buttonBox.setPadding(new Insets(5.0, 5.0, 5.0, 5.0));
        buttonBox.getChildren().addAll(openBtn, saveBtn, resetBtn, debugBtn);

         openBtn.setFocusTraversable(false);
         saveBtn.setFocusTraversable(false);
        resetBtn.setFocusTraversable(false);
        debugBtn.setFocusTraversable(false);

         openBtn.setTooltip(new Tooltip("Открывает (загружает и запускает) файлы *.rom, *.mon, *.cpu(i80), *.rks, *.odi, *.fdi"));
         saveBtn.setTooltip(new Tooltip("Сохраняет блок данных в файлы *.cpu(i80) и *.rks"));
        resetBtn.setTooltip(new Tooltip("Сбрасывает эмулятор в исходное состояние"));
        debugBtn.setTooltip(new Tooltip("Запускает отладчик"));

        setRomItem(romItem);

        final VBox  root  = new VBox(menuBar, imageView, buttonBox);
        final Scene scene = new Scene(root, -1, -1);

        primaryStage.setScene(scene);
        Constants.getCssUrl(this.getClass().getSimpleName().concat(".css"))
                .ifPresent(url -> scene.getStylesheets().add(url.toExternalForm()));
        primaryStage.show();
        //--------------------------------------------------------------------------------------------------------------

        primaryStage.setMinWidth (primaryStage.getWidth ());
        primaryStage.setMinHeight(primaryStage.getHeight());

        final double deltaW = primaryStage.getWidth () - IMAGE_WIDTH ;
        final double deltaH = primaryStage.getHeight() - IMAGE_HEIGHT;

        // Конфигурируем параметры Swing
        SwingConfig.init();

        size11Item.setSelected(true );
        size21Item.setSelected(false);
        size31Item.setSelected(false);

        // -= Обработчик отображения галки на пунктах меню: "Размер 1:1"/"Размер 2:1" =-
        imageView.widthProperty().addListener((_, _, newValue) -> {
            size11Item.setSelected(Math.round((double) newValue) == IMAGE_WIDTH       );
            size21Item.setSelected(Math.round((double) newValue) == IMAGE_DOUBLE_WIDTH);
            size31Item.setSelected(Math.round((double) newValue) == IMAGE_TRIPLE_WIDTH);
        });

        // -= Обработчик изменения размеров главного окна =-
        primaryStage.widthProperty ().addListener((_, _, newValue) ->
                setScreenSize((Double) newValue - deltaW, primaryStage.getHeight() - deltaH));
        primaryStage.heightProperty().addListener((_, _, newValue) ->
                setScreenSize(primaryStage.getWidth() - deltaW, (Double) newValue - deltaH));

        // Восстанавливаем размеры главного окна из ini-файла
        final Double iniWidth  = fSpMX.getIni(INI_SECTION_CONFIG, INI_OPTION_FORM_WIDTH , Double.class);
        final Double iniHeight = fSpMX.getIni(INI_SECTION_CONFIG, INI_OPTION_FORM_HEIGHT, Double.class);
        if ((iniWidth != null) && (iniHeight != null)) {
            primaryStage.setWidth (iniWidth );
            primaryStage.setHeight(iniHeight);
        }
        primaryStage.centerOnScreen();

        // -= Открытие файла =-
        final EventHandler<ActionEvent> openEventHandler = _ -> {
            final FileChooser chooser = new FileChooser();
            chooser.setTitle(STR_OPEN_FILE);
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(
                    "Файлы: *.rom, *.mon, *.cpu, *.rks, *.odi, *.fdi",
                    allCaseVariants("*.rom", "*.mon", "*.cpu", "*.rks", FILES_ODI_MASK, FILES_FDI_MASK)));
            chooser.setInitialDirectory(new File(getCurPath()));

            final File file = chooser.showOpenDialog(primaryStage);
            if (file != null) {
                final String fileName = file.getName().toLowerCase();

                setCurPath(file.getParent());

                boolean result = true;
                if (fileName.endsWith("rom")) {
                    result = fSpMX.loadFileROM(file);
                    if (result) {
                        fSpMX.putIni(INI_SECTION_CONFIG, INI_OPTION_ROM_FILE, fSpMX.getShortPath(file));
                        setRomItem(romItem);
                    }
                } else if (fileName.endsWith("mon")) {
                    result = fSpMX.loadFileMON(file);
                } else if (fileName.endsWith("cpu")) {
                    result = fSpMX.loadFileCPU(file);
                } else if (fileName.endsWith("rks")) {
                    result = fSpMX.loadFileRKS(file);
                } else if (fileName.endsWith("odi") || fileName.endsWith("fdi")) {
                    final ButtonType     btnA = new ButtonType("[A:]");
                    final ButtonType     btnB = new ButtonType("[B:]");
                    final ButtonType selected = showOptionDialog(ICON, "Выбор дисковода", null,
                            "В какой дисковод вставить диск?", CONFIRMATION, btnA, btnA, btnB);
                    if (!selected.getButtonData().isCancelButton()) {
                        final boolean   fdd = btnB.equals(selected);
                        diskInsertEject(fdd,  file, fdd ? diskBItem : diskAItem, primaryStage);
                    }
                }
                setTitle(primaryStage, result ? EMPTY : "(Ошибка загрузки!)");
            }
        };
         openBtn.setOnAction(openEventHandler);
        openItem.setOnAction(openEventHandler);

        // -= Управление ROM-файлами =-
        romItem.setMnemonicParsing(false);
        romItem.setOnAction(event -> {
            final File curRomFile = fSpMX.getCurRomFile();
            if ((curRomFile != null) && !showConfirmDialog(ICON, "Что делать?", null,
                    "Заменить текущий ROM-файл на встроенный?", YES_NO_OPTION).isCancelButton()) {
                fSpMX.putIni(INI_SECTION_CONFIG, INI_OPTION_ROM_FILE, EMPTY);
                fSpMX.reset (false, false);
            } else {
                final FileChooser chooser = new FileChooser();
                chooser.setTitle(STR_OPEN_FILE);
                chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("Файлы: *.rom", allCaseVariants("*.rom")));
                chooser.setInitialDirectory(new File((curRomFile != null) ? curRomFile.getParent() : getCurPath()));

                final File file = chooser.showOpenDialog(primaryStage);
                if (file != null) {
                    setCurPath(file.getParent());
                    if (fSpMX.loadFileROM(file)) {
                        fSpMX.putIni(INI_SECTION_CONFIG, INI_OPTION_ROM_FILE, fSpMX.getShortPath(file));
                    }
                }
            }
            setRomItem((CheckMenuItem) event.getSource());
        });

        // -= Вставка или извлечение диска "A" =-
        diskAItem.setMnemonicParsing(false);
        diskAItem.setOnAction(event -> diskInsertEject(false, null, (CheckMenuItem) event.getSource(), primaryStage));

        // -= Вставка или извлечение диска "B" =-
        diskBItem.setMnemonicParsing(false);
        diskBItem.setOnAction(event -> diskInsertEject(true , null, (CheckMenuItem) event.getSource(), primaryStage));

        // -= Создание пустого образа диска ODI =-
        blankOdiItem.setOnAction(_ -> {
            final FileChooser chooser = new FileChooser();
            chooser.setTitle(STR_SAVE_FILE);
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(FILES_ODI_TEXT, allCaseVariants(FILES_ODI_MASK)));
            chooser.setInitialDirectory(new File(getCurPath()));
            chooser.setInitialFileName(ODI_DEFAULT_NAME);

            final File target = chooser.showSaveDialog(primaryStage);
            if (target != null) {
                setCurPath(target.getParent());
                try {
                    // Чистая отформатированная дискета: записи каталога свободны (0xE5),
                    // как после FORMAT на реальной машине; система в неё записывается средствами CP/M
                    final byte[] blank = new byte[ODI_IMAGE_SIZE];
                    Arrays.fill(blank, (byte) 0xE5);
                    Files.write(target.toPath(), blank);
                } catch (Exception e) {
                    showMessageDialog(ICON, TITLE_ERROR, null,
                            String.format("Ошибка создания образа диска: \"%s\"%n%s", target.getName(), e), ERROR);
                }
            }
        });

        // -= Создание пустого образа диска FDI =-
        blankFdiItem.setOnAction(_ -> {
            final FileChooser chooser = new FileChooser();
            chooser.setTitle(STR_SAVE_FILE);
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(FILES_FDI_TEXT, allCaseVariants(FILES_FDI_MASK)));
            chooser.setInitialDirectory(new File(getCurPath()));
            chooser.setInitialFileName(FDI_DEFAULT_NAME);

            final File target = chooser.showSaveDialog(primaryStage);
            if (target != null) {
                setCurPath(target.getParent());
                try {
                    FloppyDiskImage.createBlankFdi(target);
                } catch (Exception e) {
                    showMessageDialog(ICON, TITLE_ERROR, null,
                            String.format("Ошибка создания образа диска: \"%s\"%n%s", target.getName(), e), ERROR);
                }
            }
        });

        // -= Конвертация образа CP/M диска в формат "Специалиста MX" =-
        convItem.setOnAction(_ -> {
            final FileChooser chooser = new FileChooser();
            chooser.setTitle(STR_OPEN_FILE);
            // Расширения в маске — подсказка, где искать образ, а не признак формата: один и
            // тот же линейный образ встречается под именами .img, .dsk и .odi, формат
            // определяется содержимым. Поэтому «Все файлы» остаётся: под ним лежит и образ,
            // переименованный вручную, и файл без расширения.
            chooser.getExtensionFilters().addAll(
                    new FileChooser.ExtensionFilter(FILES_CPM_TEXT, allCaseVariants(FILES_CPM_MASK)),
                    new FileChooser.ExtensionFilter(FILES_ANY_TEXT, allCaseVariants(FILES_ANY_MASK)));
            chooser.setSelectedExtensionFilter(chooser.getExtensionFilters().getFirst());
            chooser.setInitialDirectory(new File(getCurPath()));

            final File source = chooser.showOpenDialog(primaryStage);
            if (source == null) {
                return;
            }
            setCurPath(source.getParent());

            if (!isCpmImage(source)) {
                return;
            }

            final FileChooser saveChooser = new FileChooser();
            saveChooser.setTitle(STR_SAVE_FILE);
            saveChooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(FILES_ODI_TEXT, allCaseVariants(FILES_ODI_MASK)));
            saveChooser.setInitialDirectory(source.getParentFile());
            saveChooser.setInitialFileName (FileUtils.getFileNameWithoutExt(source).concat(".odi"));

            final File target = saveChooser.showSaveDialog(primaryStage);
            if (target != null) {
                convertCpmImage(source, target);
            }
        });

        // -= Создание пустого загрузочного образа CP/M =-
        blankItem.setOnAction(_ -> {
            final FileChooser chooser = new FileChooser();
            chooser.setTitle(STR_SAVE_FILE);
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(FILES_ODI_TEXT, allCaseVariants(FILES_ODI_MASK)));
            chooser.setInitialDirectory(new File(getCurPath()));
            chooser.setInitialFileName(ODI_DEFAULT_NAME);

            final File target = chooser.showSaveDialog(primaryStage);
            if (target != null) {
                setCurPath(target.getParent());
                createBlankCpmImage(target);
            }
        });

        // -= Добавление файлов с ПК в существующий образ CP/M =-
        addItem.setOnAction(_ -> {
            final FileChooser imageChooser = new FileChooser();
            imageChooser.setTitle(STR_OPEN_FILE);
            imageChooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(FILES_ODI_TEXT, allCaseVariants(FILES_ODI_MASK)));
            imageChooser.setInitialDirectory(new File(getCurPath()));

            final File image = imageChooser.showOpenDialog(primaryStage);
            if (image == null) {
                return;
            }
            setCurPath(image.getParent());

            if (!checkCpmImageForAppend(image)) {
                return;
            }

            final FileChooser hostChooser   =  new FileChooser();
            hostChooser.setTitle("Файлы для добавления в образ");
            hostChooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(FILES_ANY_TEXT, FILES_ANY_MASK));
            hostChooser.setInitialDirectory(image.getParentFile());

            final List<File> hostFiles = hostChooser.showOpenMultipleDialog(primaryStage);
            if (hostFiles == null) {
                return;
            }
            if (hostFiles.isEmpty()) {
                return;
            }
            setCurPath(hostFiles.getFirst().getParent());

            appendFilesToCpmImage(image, hostFiles);
        });

        // -= Сохранение файла =-
        final EventHandler<ActionEvent> saveEventHandler = _ ->
                // Диалог сохранения реализован в Swing
                FxSwingDialogLauncher.showModal(
                    BlockSaveDialog.TITLE,
                    Constants.getURL(SPMX_ICON_FILE).orElse(null),
                    primaryStage,
                    mainFrame -> {
                        final AtomicBoolean result = new AtomicBoolean(true);
                        try {
                            final BlockSaveDialog blockSaveDialog = new BlockSaveDialog(primaryStage, mainFrame);
                            if (blockSaveDialog.getResult()) {
                                final File   file     = blockSaveDialog.getFile   ();
                                final String fileName = file.getName().toLowerCase();
                                if (fileName.endsWith("cpu")) {
                                    result.getAndSet(fSpMX.saveFileCPU(
                                            file,
                                            blockSaveDialog.getBeginAddress(),
                                            blockSaveDialog.getEndAddress  (),
                                            blockSaveDialog.getStartAddress()));
                                } else if (fileName.endsWith("rks")) {
                                    result.getAndSet(fSpMX.saveFileRKS(
                                            file,
                                            blockSaveDialog.getBeginAddress(),
                                            blockSaveDialog.getEndAddress  ()));
                                }
                            }
                            blockSaveDialog.getContentPane().removeAll();
                            blockSaveDialog.dispose       ();
                        } finally {
                            if (!result.get()) {
                                setTitle(primaryStage, "(Ошибка сохранения!)");
                            }
                        }
                    });

         saveBtn.setOnAction(saveEventHandler);
        saveItem.setOnAction(saveEventHandler);

        // -= Сброс компьютера =-
        final EventHandler<ActionEvent> resetEventHandler = _ -> {
            fSpMX.reset(true, false);
            setTitle(primaryStage, EMPTY);
            // Режим клавиатуры будем сбрасывать здесь.
            fSpMX.setKeyboardMode (false);
            modeMXItem.setSelected(true );
            modeSTItem.setSelected(false);
        };
         resetBtn.setOnAction(resetEventHandler);
        resetItem.setOnAction(resetEventHandler);

        // -= Информация =-
        infoItem.setOnAction(_ -> {
            // Выполняем мгновенный останов всех устройств
            fSpMX.pause(true , true);
            // Выводим информацию
            showMessageDialog(ICON, TITLE_INFO, FONT_MONOSPACED, String.format("%s%n%s%n%n%s",
                    fSpMX.getGen().toString(), fSpMX.getCPU().toString(), fSpMX.getRAM().toString()), INFORMATION);
            // Запускаем все устройства
            fSpMX.pause(false, true);
        });

        // -= Запуск отладчика =-
         debugBtn.setOnAction(_ -> fSpMX.startDebugger());
        debugItem.setOnAction(_ -> fSpMX.startDebugger());

        // -= Изменение размеров окна программы =-
        final EventHandler<ActionEvent> sizeEventHandler = event -> {
            final CheckMenuItem checkMenuItem = (CheckMenuItem) event.getSource();
            if (       size11Item.equals(checkMenuItem)) {
                primaryStage.setWidth (deltaW + IMAGE_WIDTH );
                primaryStage.setHeight(deltaH + IMAGE_HEIGHT);
            } else if (size21Item.equals(checkMenuItem)) {
                primaryStage.setWidth (deltaW + IMAGE_DOUBLE_WIDTH );
                primaryStage.setHeight(deltaH + IMAGE_DOUBLE_HEIGHT);
            } else {
                primaryStage.setWidth (deltaW + IMAGE_TRIPLE_WIDTH );
                primaryStage.setHeight(deltaH + IMAGE_TRIPLE_HEIGHT);
            }
            primaryStage.centerOnScreen();
        };
        size11Item.setOnAction(sizeEventHandler);
        size21Item.setOnAction(sizeEventHandler);
        size31Item.setOnAction(sizeEventHandler);

        exitItem.setOnAction(_ -> primaryStage.fireEvent(new WindowEvent(primaryStage, WINDOW_CLOSE_REQUEST)));

        // -= Режим работы клавиатуры =-
        modeMXItem.setOnAction(_ -> fSpMX.setKeyboardMode(false));
        modeSTItem.setOnAction(_ -> fSpMX.setKeyboardMode(true ));

        // -= Выбор процессора (CPU) =-
        cpuI8080Item.setOnAction(_ -> switchCpu(false, cpuI8080Item, cpuZ80Item));
        cpuZ80Item  .setOnAction(_ -> switchCpu(true,  cpuI8080Item, cpuZ80Item));

        // -= Установка тактовой частоты CPU =-
        cpuFrequencyItem.setOnAction(_ -> {
            final CpuFrequencyDialog dialog = new CpuFrequencyDialog(
                    500_000,  fSpMX.getGen().getPeakClockSpeed(), fSpMX.getGen().getClockSpeed());
            dialog.initOwner(primaryStage);
            dialog.showAndWait().ifPresent(fSpMX.getGen()::setClockSpeed);
        });

        // -= Эксперименты: время механики головки НГМД =-
        fdcMechanicsItem.setOnAction(_ -> fSpMX.setFdcHeadMechanics(fdcMechanicsItem.isSelected()));

        // -= О программе =-
        aboutItem.setOnAction(_ -> {
            String name      = "Эмулятор \"".concat(SPMX_NAME).concat("\"");
            String version   = "x.x.x.x";
            String copyright = "Copyright © 2026 \"AVSh Software\" (Александр Шевцов)";

            final Optional<InputStream> optIS = getResourceAsStream(SPMX_PROP_FILE);
            if (optIS.isPresent()) {
                try (InputStreamReader isr    = new InputStreamReader(optIS.get(), StandardCharsets.UTF_8)) {
                    final Properties property = new Properties();
                    property.load(isr);
                    name      = property.getProperty("productName"  , name     );
                    version   = property.getProperty("versionNumber", version  );
                    copyright = property.getProperty("copyright"    , copyright);
                } catch (IOException _) {
                    //
                }
            }
            showMessageDialog(ICON, TITLE_INFO, null,
                    String.format("%s v%s%n%n%s", name, version, copyright), INFORMATION);
        });

        // -= Обработка событий клавиатуры "нажатие" (перехватываем события до всех обработчиков) =-
        scene.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (!event.isConsumed() && fSpMX.keyCodeReceiver(true , event.getCode(), event.getText())) {
                 event.consume   ();
            }
        });

        // -= Обработка событий клавиатуры "отпускание" (перехватываем события до всех обработчиков) =-
        scene.addEventFilter(KeyEvent.KEY_RELEASED, event -> {
            if (!event.isConsumed() && fSpMX.keyCodeReceiver(false, event.getCode(), event.getText())) {
                 event.consume   ();
            }
        });

        // -= Обработка событий клавиатуры "нажатие" =-
        scene.onKeyPressedProperty().setValue(event -> {
            if (event.isConsumed()) {
                return;
            }

            switch (event.getCode()) {
                // Нажатие на клавишу "Pause" приостанавливает компьютер
                case PAUSE:
                    if (fSpMX.isPaused()) {
                        fSpMX.pause(false, true);
                        setTitle(primaryStage, EMPTY);
                    } else {
                        fSpMX.pause(true , true);
                        setTitle(primaryStage, "(пауза)");
                    }
                    event.consume();
                    break;
                // Нажатие на клавишу "Scroll Lock" запускает отладчик
                case SCROLL_LOCK:
                    fSpMX.startDebugger();
                    event.consume      ();
                    break;
                default:
            }
        });

        // -= Обработка событий фокуса окна =-
        primaryStage.focusedProperty().addListener((_, _, isNowFocused) -> {
            if (Boolean.FALSE.equals(isNowFocused)) {
                // Если окно теряет фокус, то сбрасываем буфер клавиатуры
                fSpMX.clearKeyBuffer();
            }
        });

        // -= Обработка событий закрытия окна =-
        primaryStage.setOnCloseRequest(_ -> {
            try {
                // Запоминаем размеры формы в ini-файле
                fSpMX.putIni(INI_SECTION_CONFIG, INI_OPTION_FORM_WIDTH , primaryStage.getWidth ());
                fSpMX.putIni(INI_SECTION_CONFIG, INI_OPTION_FORM_HEIGHT, primaryStage.getHeight());
                // Сохраняем ini-файл
                fSpMX.storeIni();
            }  catch (Exception e) {
                showMessageDialog(ICON, TITLE_ERROR, null, e.toString(), ERROR);
            }
            // Завершаем приложение JavaFX
            Platform.exit();
        });
    }

    @Override
    public void stop() {
        try {
            super.stop();
            if (fScreenCanvas != null) {
                // Останавливаем таймер перерисовки экрана
                fScreenCanvas.dispose();
            }
            // Останавливаем компьютер
            fSpMX.pause(true, true);
            // Прерываем поток тактового генератора
            fSpMX.getGenThread().interrupt();
            // Закрываем открытые ресурсы запоминающих устройств
            fSpMX.getMemoryManager().close();
        } catch (Exception e) {
            writeErrorLog (e);
        }
        // Завершаем приложение
        System.exit(0);
    }

    /**
     * Выставляет размер ноды экрана по доступному месту с сохранением пропорции.
     * Пропорцию раньше держал внутренний letterbox {@code ImageView} с
     * {@code preserveRatio}; у жёсткой канвы он вычисляется явно.
     *
     * @param availW доступная ширина  (ширина окна минус элементы интерфейса)
     * @param availH доступная высота (высота окна минус элементы интерфейса)
     */
    private void setScreenSize(final double availW, final double availH) {
        final double scale = Math.min(availW / IMAGE_WIDTH, availH / IMAGE_HEIGHT);
        fScreenCanvas.setWidth (IMAGE_WIDTH  * scale);
        fScreenCanvas.setHeight(IMAGE_HEIGHT * scale);
    }

    /**
     * Формирует заголовок главного окна.
     *
     * @param stage главная сцена
     * @param title заголовок
     */
    private void setTitle(final @NotNull Stage stage, final @NotNull String title) {
        stage.setTitle(String.format(
                "[%s][%s] - %s %s", fSpMX.getCurMonName(), fSpMX.getCPU().getName(), fSpMX.getProductName(), title));
    }

    /**
     * Вставляет или извлекает диск в/из дисковод(а).
     *
     * @param fdd            false = "A" / true = "B"
     * @param file           файл с образом диска, если null, то запускается диалог выбора файла
     * @param targetMenuItem целевой пункт меню, отображающий состояние диска
     * @param stage          главная сцена
     */
    private void diskInsertEject(final boolean fdd,
                                 File file,
                                 final @NotNull CheckMenuItem targetMenuItem,
                                 final @NotNull Stage stage) {

        boolean insert = true; // По умолчанию вставка диска

        if (file == null) {
            final FileChooser chooser = new FileChooser();
            chooser.setTitle(STR_OPEN_FILE);
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(FILES_FDD_TEXT, allCaseVariants(FILES_FDD_MASK)));
            chooser.setInitialDirectory(new File(getCurPath()));

            insert = (file = chooser.showOpenDialog(stage)) != null;
            if (insert) {
                setCurPath(file.getParent());
            }
        }

        final String diskName = fdd ? DISK_B : DISK_A;
        if (insert) {
            final String fileName = "\"".concat(file.getName()).concat("\"");
            try {
                fSpMX.insertDisk(fdd, file);
                targetMenuItem.setSelected(true );
                targetMenuItem.setText(diskName.concat(fileName));
                setDiskFile(fdd, file);
            } catch (Exception e) {
                try {
                    fSpMX.ejectDisk(fdd);
                } catch (Exception e1) {
                    // Вторичная ошибка при очистке после неудачной вставки - не затирает главную причину
                    e1.printStackTrace();
                }
                targetMenuItem.setSelected(false);
                targetMenuItem.setText(diskName.concat(NO_DISK));
                setDiskFile(fdd, null);

                showMessageDialog(ICON, TITLE_ERROR, null,
                        String.format("Ошибка вставки образа диска: %s%n%s", fileName, e), ERROR);
            }
        } else {
            try {
                fSpMX.ejectDisk(fdd);
            } catch (Exception e) {
                // Изменённый FDI-образ не сохранился - диск всё равно извлекается
                showMessageDialog(ICON, TITLE_ERROR, null,
                        String.format("Ошибка сохранения образа диска:%n%s", e), ERROR);
            }
            targetMenuItem.setSelected(false);
            targetMenuItem.setText(diskName.concat(NO_DISK));
            setDiskFile(fdd, null);
        }
    }

    /**
     * Запоминает файл образа, вставленного в дисковод.
     *
     * @param fdd  false = "A" / true = "B"
     * @param file файл образа или null, если дисковод пуст
     */
    private void setDiskFile(final boolean fdd, final File file) {
        if (fdd) {
            fDiskBFile = file;
        } else {
            fDiskAFile = file;
        }
    }

    /**
     * Проверяет, что образ не вставлен в дисководы "A" или "B".
     *
     * <p>Сравниваются реальные пути: одно и то же имя в разных папках — разные образы,
     * а {@code ..} и относительные звенья пути не должны прятать занятый файл.
     * Если пути привести не удалось (файла ещё нет), сравниваются абсолютные пути.
     *
     * @param image файл образа
     * @return имя дисковода ({@code "[A:]"} или {@code "[B:]"}), если образ занят, иначе null
     */
    private String getBusyDisk(final @NotNull File image) {
        for (int drive = 0; drive < 2; drive++) {
            final File inserted = (drive == 0) ? fDiskAFile : fDiskBFile;
            if ((inserted != null) && isSameFile(inserted, image)) {
                return (drive == 0) ? "[A:]" : "[B:]";
            }
        }
        return null;
    }

    /**
     * Сравнивает два файла по реальному (или, если его нет, абсолютному нормализованному) пути.
     *
     * @param first  первый файл
     * @param second второй файл
     * @return true — это один и тот же файл
     */
    private static boolean isSameFile(final @NotNull File first, final @NotNull File second) {
        return toRealPath(first).equals(toRealPath(second));
    }

    /**
     * Возвращает путь файла, приведённый к каноническому виду.
     *
     * @param file файл
     * @return реальный путь или абсолютный нормализованный, если файла нет
     */
    private static String toRealPath(final @NotNull File file) {
        try {
            return file.toPath().toRealPath().toString();
        } catch (IOException _) {
            return file.toPath().toAbsolutePath().normalize().toString();
        }
    }

    /**
     * Переключает активный процессор и восстанавливает состояние пунктов меню, если переключение запрещено.
     *
     * @param isZ80     true = сделать активным Z80, false = сделать активным I8080
     * @param i8080Item пункт меню процессора I8080
     * @param z80Item   пункт меню процессора Z80
     */
    private void switchCpu(final boolean isZ80,
                           final @NotNull RadioMenuItem i8080Item,
                           final @NotNull RadioMenuItem z80Item) {

        if (fSpMX.switchCpu(isZ80)) {
            setTitle(fSpMX.getPrimaryStage(), EMPTY);
        } else {
            // Переключение процессора при открытом отладчике запрещено
            i8080Item.setSelected(!fSpMX.isZ80());
              z80Item.setSelected( fSpMX.isZ80());
            showMessageDialog(ICON, TITLE_INFO, null,
                    "Переключение процессора недоступно при открытом отладчике.",
                    WARNING);
        }
    }

    /**
     * Проверяет, что выбранный файл — образ, который конвертер умеет разбирать, и спрашивает
     * подтверждение, если образ уже от «Специалиста MX».
     *
     * <p>Проверка та же, что у открытия образа: файл размером {@code 819200} байт бывает и
     * диском другой ОС, а диск Ориона и Корвета ПЗУ «Специалиста MX» не запустит — пара байтов
     * загрузчика у них своя. Поэтому совпадения размера мало, и сообщение об отказе называет
     * настоящую причину, а не предлагает список размеров, среди которых размер отвергнутого
     * файла уже есть.
     *
     * <p>Образ с валидной парой конвертировать не запрещено: пересборка полезна, когда в
     * образе битый каталог или его надо сжать. Но чаще такой файл уже готов, и пересборка
     * для него бессмысленна, поэтому спрашиваем явно.
     *
     * <p>Вопрос задаётся только после {@link DiskProfileFactory#detect(File)}: пара байтов
     * сходится и у диска другой ОС в том же формате на 800 КБ, а такой диск — не CP/M, и
     * предлагать его пересборку было бы обманом. Диск без каталога CP/M отсекается раньше,
     * сообщением об отказе, поэтому до вопроса доходят только разобранные образы.
     *
     * @param file выбранный файл
     * @return true — файл можно конвертировать
     */
    private boolean isCpmImage(@NotNull final File file) {
        try {
            DiskProfileFactory.detect(file);

        } catch (final IOException e) {
            showMessageDialog(ICON, TITLE_ERROR, null, String.format(
                    "Не удалось прочитать образ: %s%n%s", file.getName(), e.getLocalizedMessage()), ERROR);
            return false;
        }

        if (isSpecialistImage(file)) {
            return ButtonBar.ButtonData.YES == showConfirmDialog(ICON, TITLE_INFO, null, String.format(
                    "Образ %s уже от «Специалиста MX» и запустится на эмуляторе.%n%n"
                            + "Пересобрать его всё равно?", file.getName()), YES_NO_OPTION);
        }
        return true;
    }

    /**
     * Проверяет, что образ уже в формате «Специалиста MX»: ПЗУ запустит его без пересборки.
     *
     * @param file проверяемый образ
     * @return true — пара байтов загрузчика сходится
     */
    private static boolean isSpecialistImage(@NotNull final File file) {
        try {
            return DiskProfileFactory.hasLoaderPair(Files.readAllBytes(file.toPath()));
        } catch (final IOException _) {
            return false;
        }
    }

    /**
     * Конвертирует образ CP/M с другого компьютера в образ «Специалиста MX» с загрузчиком и CP/M
     * из ресурсов: файлы переносятся как есть, системная область берётся из ресурса.
     *
     * @param source исходный образ
     * @param target файл, куда пишется результат
     */
    private void convertCpmImage(final @NotNull File source, final @NotNull File target) {
        try {
            final DiskProfile sourceProfile = DiskProfileFactory.detect(source);
            final List<CpmImageReader.CpmFile> files = DiskProfileFactory.readAllFiles(source);

            final CpmImageWriter writer = new CpmImageWriter(DiskProfile.SPECIALIST_MX, true);
            writer.writeFiles(files, true);
            writer.saveTo    (target);

            showMessageDialog(ICON, TITLE_INFO, null, String.format(
                    "Образ сконвертирован: %s%n%nФормат источника: %s%nПеренесено файлов: %d%n%nФайл: %s",
                    source.getName(), sourceProfile.getName(), files.size(), target.getPath()), INFORMATION);

        } catch (IOException | RuntimeException e) {
            showMessageDialog(ICON, TITLE_ERROR, null,
                    String.format("Ошибка конвертации образа: %s%n%s", source.getName(), e), ERROR);
        }
    }

    /**
     * Создаёт пустой загрузочный образ «Специалиста MX»: загрузчик, BDOS и BIOS берутся из
     * ресурсов проекта, остальное место на диске свободно.
     *
     * @param target файл, куда пишется образ
     */
    private void createBlankCpmImage(final @NotNull File target) {
        try {
            new CpmImageWriter(DiskProfile.SPECIALIST_MX, true).saveTo(target);

            showMessageDialog(ICON, TITLE_INFO, null, String.format(
                    "Создан пустой загрузочный образ CP/M для \"%s\"%n%n%s",
                    SPMX_NAME, target.getPath()), INFORMATION);

        } catch (IOException | RuntimeException e) {
            showMessageDialog(ICON, TITLE_ERROR, null,
                    String.format("Ошибка создания образа: %n%s", e), ERROR);
        }
    }

    /**
     * Проверяет образ перед добавлением в него файлов с ПК.
     *
     * <p>Занятый образ проверяется до выбора файлов — иначе ошибка прилетит уже после всех
     * диалогов. Всё остальное (существование, защита от записи, раскладка) — в
     * {@link CpmImageWriter#checkAppendable(File, DiskProfile)}.
     *
     * @param image выбранный файл образа
     * @return true — в образ можно писать
     */
    private boolean checkCpmImageForAppend(final @NotNull File image) {
        final String busyDisk = getBusyDisk(image);
        if (busyDisk != null) {
            showMessageDialog(ICON, TITLE_ERROR, null, String.format(
                    "Образ \"%s\" вставлен в дисковод %s.%n%nВыньте диск из дисковода и повторите попытку.",
                    image.getName(), busyDisk), WARNING);
            return false;
        }

        final String problem = CpmImageWriter.checkAppendable(image, DiskProfile.SPECIALIST_MX);
        if (problem != null) {
            showMessageDialog(ICON, TITLE_ERROR, null, problem, ERROR);
            return false;
        }
        return true;
    }

    /**
     * Дописывает файлы с ПК в существующий образ «Специалиста MX» и перезаписывает образ на диске.
     *
     * <p>Совпадающие имена — решение пользователя: заменить файл в образе или дописать копию
     * под именем {@code NAME~1.EXT}. Сначала пишется, затем перечитывается каталог из собранного
     * образа — если разбор не сходится, файл на диске не трогается вовсе. Ошибка сохранения
     * откатывает образ к исходным байтам: половина нового пакета в образе хуже, чем ничего.
     *
     * @param image     образ, куда пишем
     * @param hostFiles файлы с ПК
     */
    private void appendFilesToCpmImage(final @NotNull File image, final @NotNull List<File> hostFiles) {
        final DiskProfile profile = DiskProfile.SPECIALIST_MX;
        try {
            final CpmImageWriter  writer = new CpmImageWriter(image, profile);
            final List<String> conflicts = writer.findNameConflicts(hostFiles, 0);

            // Внутри пакета режим один на весь список: спросим один раз до записи.
            boolean overwrite = false;
            if (!conflicts.isEmpty()) {
                final ButtonType btnReplace = new ButtonType("Заменить"      );
                final ButtonType btnKeep    = new ButtonType("Дописать копию");
                final ButtonType selected = showOptionDialog(ICON, "Файлы уже есть в образе", null,
                        String.format(
                                "В образе уже есть файлы с такими именами (%d):%n%s%n%n"
                                        + "Заменить — старые файлы будут удалены из образа и записаны заново.%n"
                                        + "Дописать копию — останутся оба, новые получат имена NAME~1.EXT.",
                                conflicts.size(), formatNameList(conflicts)),
                        CONFIRMATION, btnKeep, btnReplace, btnKeep);
                if (selected.getButtonData().isCancelButton()) {
                    return;
                }
                overwrite = btnReplace.equals(selected);
            }

            writer.writeHostFiles(hostFiles, 0, overwrite);

            // Каталог перечитывается из побайтово собранного образа: так видно, какие имена
            // действительно получились после 8.3, суффикса ~N и отбрасывания папок.
            final List<CpmImageReader.CpmFile> filesAfter =
                       CpmImageReader.readAllFiles(writer.getImageData(), profile  );
            if (!CpmImageWriter.containsHostFiles(hostFiles,  filesAfter, overwrite)) {
                showMessageDialog(ICON, TITLE_ERROR, null, String.format(
                        "Запись отменена: прочитанный каталог не содержит всех добавленных файлов.%n%n"
                                + "Образ \"%s\" не изменён.", image.getName()), ERROR);
                return;
            }

            final byte[] original = Files.readAllBytes(image.toPath());
            try {
                writer.saveTo(image);
            } catch (IOException | RuntimeException e) {
                Files.write(image.toPath(), original );
                throw e;
            }

            showMessageDialog(ICON, TITLE_INFO, null, String.format(
                    "Файлы добавлены в образ: %s%n%nДобавлено файлов: %d%nРежим совпадающих имён: %s%n"
                        + "Записей каталога занято: %d из %d%n%nФайл: %s",
                        image.getName(),
                    hostFiles.size   (),
                    conflicts.isEmpty()
                            ? "совпадений не было"
                            : (overwrite ? "замена" : "копия с суффиксом ~N"),
                    writer.getUsedDirEntries(),
                    writer.getDirEntries    (),
                     image.getPath          ()), INFORMATION);

        } catch (IOException | RuntimeException e) {
            showMessageDialog(ICON, TITLE_ERROR, null,
                    String.format("Ошибка добавления файлов в образ: %s%n%s", image.getName(), e), ERROR);
        }
    }

    /**
     * Формирует список имён для диалога — по одному в строке, не длиннее десяти строк.
     *
     * @param names имена файлов
     * @return текст списка
     */
    private static String formatNameList(final @NotNull List<String> names) {
        final StringBuilder sb = new StringBuilder();
        final int lines = Math.min(names.size(), 10);
        for (int i = 0; i < lines; i++) {
            sb.append("  ").append(names.get(i)).append('\n');
        }
        if (names.size() > lines) {
            sb.append(String.format("  …и ещё %d%n", names.size() - lines));
        }
        return sb.toString();
    }

    /**
     * Устанавливает параметры пункта меню для отображения/управления ROM-файл(а/ом) эмулятора.
     */
    private void setRomItem(final @NotNull CheckMenuItem romItem) {
        final File romFile = fSpMX.getCurRomFile();
        if (romFile == null) {
            romItem.setSelected(false);
            //romItem.setToolTipText(EMPTY) - нет этого в FX
            romItem.setText(ROM_PREF.concat("встроенный"));
        } else {
            romItem.setSelected(true );
            //romItem.setToolTipText(romFile.getPath()) - нет этого в FX
            romItem.setText(ROM_PREF.concat("\"").concat(romFile.getName()).concat("\""));
        }
    }
}
