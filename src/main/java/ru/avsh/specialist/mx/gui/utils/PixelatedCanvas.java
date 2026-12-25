package ru.avsh.specialist.mx.gui.utils;

import javafx.animation.AnimationTimer;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.image.Image;

/**
 * Нода экрана машины: Canvas, который рисует образ экрана в свой размер
 * с выключенным сглаживанием — пиксели остаются чёткими при любом масштабе.
 * <p>
 * Публичная замена хука {@code PixelatedImageView}: у {@link GraphicsContext}
 * есть {@code setImageSmoothing(false)} со времён JavaFX 2.2, а внутренности
 * Prism ({@code impl_createPeer}, {@code com.sun.prism.*}) на современных
 * JavaFX закрыты и между релизами переезжают.
 * <p>
 * Размер канвы задаётся извне слушателями размеров главного окна; пропорцию
 * держит вычисление масштаба у слушателей (здесь только рисование).
 */
public class PixelatedCanvas extends Canvas {
    private final Image           fImage;
    private final GraphicsContext fGC   ;
    private final AnimationTimer  fTimer;

    /**
     * Создаёт канву для указанного образа и запускает таймер перерисовки.
     *
     * @param image образ экрана машины (экземпляр {@code Screen})
     */
    public PixelatedCanvas(final Image image) {
        super();
        fImage = image;
        fGC    = getGraphicsContext2D();

        fTimer = new AnimationTimer() {
            @Override
            public void handle(final long now) {
                render();
            }
        };
        fTimer.start();
    }

    /**
     * Рисует текущее содержимое образа в весь размер канвы.
     */
    private void render() {
        final double width  = getWidth ();
        final double height = getHeight();
        if ((width > 0.0) && (height > 0.0)) {
            // Выключаем сглаживание на каждом пульсе: после изменения размера
            // канвы состояние контекста не обязано сохраняться
            fGC.setImageSmoothing(false);
            fGC.drawImage(fImage, 0.0, 0.0, width, height);
        }
    }

    /**
     * Канва жёсткая: VBox раскладывает её по явно заданным размерам,
     * как прежний {@code ImageView}, а не растягивает на свободное место.
     *
     * @return всегда false
     */
    @Override
    public boolean isResizable() {
        return false;
    }

    /**
     * Останавливает таймер перерисовки (при закрытии главного окна).
     */
    public void dispose() {
        fTimer.stop();
    }
}
