package ru.avsh.specialist.mx.gui.utils;

import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.layout.Background;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import org.jetbrains.annotations.NotNull;
import ru.avsh.specialist.mx.gui.swing.utils.StubMainFrame;

import javax.swing.*;
import java.awt.*;
import java.net.URL;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Помощник модальных диалогов Swing в приложении на JavaFX.
 * <p>
 * Диалог Swing ничего не знает о сценах JavaFX, поэтому модальность собирается из двух
 * частей: интерфейс главного окна отключается на уровне FX-сцены, а поверх него показывается
 * невидимый {@code WINDOW_MODAL}-блокиратор. Он перехватывает фокус, когда пользователь
 * кликает по главному окну, — слушатель сразу возвращает фокус в открытый диалог.
 * <p>
 * Диалог привязан к главной сцене: от неё берутся и модальность, и положение по центру.
 * Вызов из любого потока самостоятельно переводится в поток JavaFX.
 *
 * @author -=AVSh=-
 */
public final class FxSwingDialogLauncher {

    private FxSwingDialogLauncher() {
        //
    }

    /**
     * Выводит диалог Swing как модальный по отношению к главному окну JavaFX.
     * <p>
     * Фабрика вызывается в потоке Swing и обязана вернуть управление только после закрытия
     * диалога, то есть внутри неё должен быть блокирующий показ модального окна.
     *
     * @param title         заголовок окна-владельца диалога
     * @param imageLocation иконка окна-владельца
     * @param primaryStage  главная сцена JavaFX
     * @param factory       фабрика диалога Swing; получает невидимый Frame-владелец
     * @return true - диалог выведен (вывод выполнен или поставлен в очередь потока JavaFX);
     *         false - вывод невозможен без главной сцены, и вызывающий обязан отменить всё,
     *         что подготовил ради диалога: снять паузы и освободить признак занятого отладчика
     */
    public static boolean showModal(final String title,
                                    final URL imageLocation,
                                    final Stage primaryStage,
                                    final Consumer<Frame> factory) {

        if (       (primaryStage != null)
                && (primaryStage.getScene() != null)
                && (primaryStage.getScene().getRoot() != null)
                && (factory      != null)) {

            launch(title, imageLocation, primaryStage, factory);
            return true;
        }
        return false;
    }

    /**
     * Устанавливает вывод диалога Swing в центре главного окна.
     * <p>
     * Без главной сцены центр брать неоткуда - тогда диалог выводится в центре экрана.
     *
     * @param primaryStage главная сцена JavaFX
     * @param swingDialog  диалог Swing
     */
    public static void setCenterLocation(final Stage primaryStage, final Window swingDialog) {
        if (swingDialog != null) {
            if (primaryStage != null) {
                // Центрируем относительно того экрана, на котором стоит главное окно
                final Point centralPoint = getCenterOfPrimaryStage(primaryStage);
                swingDialog.setLocation(
                        (int) (centralPoint.getX() - (swingDialog.getWidth()  / 2.0D)),
                        (int) (centralPoint.getY() - (swingDialog.getHeight() / 2.0D)));
            } else {
                swingDialog.setLocationRelativeTo(null);
            }
        }
    }

    /**
     * Блокирует главное окно, показывает диалог через фабрику и разблокирует окно после
     * закрытия диалога - независимо от того, завершилась фабрика или упала.
     * <p>
     * Поднимаются два ресурса: отключённый интерфейс главного окна и окно-блокиратор
     * модальности. Освобождаются в обратном порядке, как при работе со стеком: первым
     * снимается окно-блокиратор, поднятое последним, и только затем главному окну
     * возвращается активность - иначе разблокированное окно осталось бы под живым
     * блокиратором.
     * <p>
     * Работает с окнами JavaFX, поэтому вызов из чужого потока переводится в поток JavaFX.
     *
     * @param title         заголовок окна-владельца диалога
     * @param imageLocation иконка окна-владельца
     * @param primaryStage  главная сцена JavaFX
     * @param factory       фабрика диалога Swing
     */
    private static void launch(final String title,
                               final URL imageLocation,
                               final @NotNull Stage primaryStage,
                               final @NotNull Consumer<Frame> factory) {

        final Runnable launchTask = () -> {
            // Центр главного окна: стаб и блокиратор должны жить на его мониторе.
            // setLocationRelativeTo(null) уводит на дефолтный экран Java, который
            // в двухмониторной раскладке может оказаться другим монитором
            // координаты за пределами рабочего стола Mutter при маппинге
            // возвращает в рабочую область - окно вылезало на соседнем мониторе
            final Point centralPoint = getCenterOfPrimaryStage(primaryStage);
            final AtomicReference<Window> ownerRef = new AtomicReference<>();
            final Stage modalBlocker = createBlocker(primaryStage, centralPoint, ownerRef);

            primaryStage.getScene().getRoot().setDisable(true);
            modalBlocker.show    ();

            SwingUtilities.invokeLater(() -> {
                try (final StubMainFrame stub = StubMainFrame.create(title, imageLocation)) {
                    stub.setLocation(centralPoint);
                    ownerRef.set    (stub);
                    factory.accept  (stub);
                } finally {
                    ownerRef.set    (null);
                    Platform.runLater(() -> {
                        modalBlocker.close   ();
                        primaryStage.getScene().getRoot().setDisable(false);
                        primaryStage.toFront ();
                        primaryStage.requestFocus();
                    });
                }
            });
        };

        if (Platform.isFxApplicationThread()) {
            launchTask.run();
        } else {
            Platform.runLater(launchTask);
        }
    }

    /**
     * Создаёт невидимое окно-блокиратор модальности главного окна.
     *
     * @param primaryStage главная сцена JavaFX
     * @param centralPoint центральная точка главного окна
     * @param ownerRef     ссылка на открытый диалог (непустая, пока диалог показан)
     * @return окно-блокиратор, ещё не показанное
     */
    private static Stage createBlocker(final @NotNull Stage primaryStage,
                                       final @NotNull Point centralPoint,
                                       final @NotNull AtomicReference<Window> ownerRef) {

        // Сцена обязательна: у стейджа без сцены Glass держит дефолтный размер GTK
        // (200x200), потому что однопиксельный размер после вычитания декораций
        // выходит неположительным и отбрасывается ('gtk_window_resize: height > 0')
        // - на повторных открытиях блокиратор был виден чёрным прямоугольником
        final Region emptyRoot   =   new Region();
        emptyRoot.setBackground(Background.EMPTY);

        final Scene scene = new Scene(emptyRoot, 1.0D, 1.0D);
        scene.setFill(Color.TRANSPARENT);

        final Stage modalBlocker = new Stage (StageStyle.UTILITY   );
                    modalBlocker.initOwner   (primaryStage         );
                    modalBlocker.initModality(Modality.WINDOW_MODAL);
                    modalBlocker.setOpacity  (0.0D );
                    modalBlocker.setScene    (scene);
                    modalBlocker.setX(centralPoint.getX());
                    modalBlocker.setY(centralPoint.getY());
                    modalBlocker.focusedProperty().addListener((_, _, isFocused) ->
        {
            final Window owner = ownerRef.get();
            if (Boolean.TRUE.equals(isFocused) && (owner != null)) {
                SwingUtilities.invokeLater(() -> {
                    owner.toFront     ();
                    owner.requestFocus();
                });
            }
        });
        return modalBlocker;
    }

    @NotNull
    private static Point getCenterOfPrimaryStage(final @NotNull Stage primaryStage) {
        return new Point(
                (int) (primaryStage.getX() + (primaryStage.getWidth () / 2.0D)),
                (int) (primaryStage.getY() + (primaryStage.getHeight() / 2.0D)));
    }
}
