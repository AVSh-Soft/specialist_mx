package ru.avsh.specialist.mx.gui.utils;

import javafx.application.Platform;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import ru.avsh.specialist.mx.gui.swing.utils.StubMainFrame;

import javax.swing.*;
import java.awt.*;
import java.net.URL;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public final class FxSwingDialogLauncher {

    private FxSwingDialogLauncher() {
        //
    }

    /**
     * Выводит диалог Swing в среде JavaFX.
     *
     * @param title         заголовок
     * @param imageLocation иконка
     * @param primaryStage  главная сцена JavaFX
     * @param factory       фабрика диалога Swing
     */
    public static void showModal(final String           title        ,
                                 final URL              imageLocation,
                                 final Stage            primaryStage ,
                                 final Consumer<Frame>  factory       ) {

        if ((primaryStage == null) || (factory == null)) {
            return;
        }

            final Runnable              launchTask = () -> {
            final AtomicReference<Window> ownerRef =           new AtomicReference<>();
            final           Stage     modalBlocker = lockStage(primaryStage, ownerRef);

            SwingUtilities.invokeLater(() -> {
                try (StubMainFrame    stub = StubMainFrame.create(title, imageLocation)) {
                    ownerRef.set     (stub);
                     factory.accept  (stub);
                } finally {
                    ownerRef.set     (null);
                    Platform.runLater(() -> {
                        unlockStage(primaryStage, modalBlocker);
                        primaryStage.toFront     ();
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
     * Устанавливает вывод диалога Swing в центре экрана.
     *
     * @param primaryStage главная сцена JavaFX
     * @param swingDialog  диалог Swing
     */
    public static void setCenterLocation(final Stage primaryStage, final Window swingDialog) {
        if (swingDialog != null) {
            if (primaryStage != null) {
                // Находим экран, на котором находится primaryStage, и центрируем JDialog на нём
                final double centerX = primaryStage.getX() + (primaryStage.getWidth () / 2.0);
                final double centerY = primaryStage.getY() + (primaryStage.getHeight() / 2.0);
                swingDialog.setLocation(
                        (int) (centerX - (swingDialog.getWidth () / 2.0)),
                        (int) (centerY - (swingDialog.getHeight() / 2.0)));

            } else {
                swingDialog.setLocationRelativeTo(null);
            }
        }
    }

    private static Stage lockStage(final Stage primaryStage, final AtomicReference<Window> ownerRef) {
        if ((primaryStage.getScene() != null) && (primaryStage.getScene().getRoot() != null)) {
             primaryStage.getScene().getRoot().setDisable(true);
        }

        final Stage modalBlocker = new Stage (StageStyle.UTILITY   );
                    modalBlocker.initOwner   (primaryStage         );
                    modalBlocker.initModality(Modality.WINDOW_MODAL);
                    modalBlocker.setOpacity  (0);
                    modalBlocker.setWidth    (1);
                    modalBlocker.setHeight   (1);
                    modalBlocker.setX        (-10000);
                    modalBlocker.setY        (-10000);

        // При клике по заблокированному primaryStage ОС переводит
        // фокус на modalBlocker, а мы сразу возвращаем его в Swing-диалог
        modalBlocker.focusedProperty().addListener((obs, wasFocused, isFocused) -> {
            if (Boolean.TRUE.equals(isFocused)) {
                final Window owner = ownerRef.get();
                if (         owner != null) {
                    SwingUtilities.invokeLater(() -> {
                        owner.toFront     ();
                        owner.requestFocus();
                    });
                }
            }
        });

        modalBlocker.show();
        return modalBlocker;
    }

    private static void unlockStage(final Stage primaryStage, final Stage modalBlocker) {
        if ((primaryStage.getScene() != null) && (primaryStage.getScene().getRoot() != null)) {
             primaryStage.getScene().getRoot().setDisable(false);
        }
        if (modalBlocker != null) {
            modalBlocker.close();
        }
    }
}

