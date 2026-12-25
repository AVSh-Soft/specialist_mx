package ru.avsh.specialist.mx.gui.swing.utils;

import javax.swing.text.BadLocationException;
import javax.swing.text.DefaultCaret;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.awt.geom.Rectangle2D;
import java.io.Serial;

/**
 * Класс "Широкая каретка".
 *
 * @author O'Reilly and -=AVSh=-
 */
public class WideCaret extends DefaultCaret {
    @Serial
    private static final long serialVersionUID = -8622932384077305706L;

    /**
     * Конструктор.
     *
     * @param rate the rate in milliseconds, 0 to stop blinking
     */
    public WideCaret(final int rate) {
        setBlinkRate(rate);
    }

    @Override
    protected synchronized void damage(final Rectangle rectangle) {
        if (rectangle != null) {
            x = rectangle.x;
            y = rectangle.y;
            height = rectangle.height;
            if (width <= 0) {
                width = getComponent().getWidth();
            }
            repaint();
        }
    }

    @Override
    public void paint(final Graphics graphics) {
        final JTextComponent component = getComponent();
        if (component != null) {
            final char dotChar;
            final Rectangle2D rect2D;
            try {
                final int dot = getDot();
                rect2D = component.modelToView2D(dot);
                if (rect2D == null) {
                    return;
                }
                dotChar = component.getText(dot, 1).charAt(0);
            } catch (BadLocationException _) {
                return;
            }

            final int rx = (int) Math.floor(rect2D.getX());
            final int ry = (int) Math.floor(rect2D.getY());
            final int rh = (int) Math.ceil (rect2D.getHeight());

            if ((x != rx) || (y != ry)) {
                repaint();
                x = rx;
                y = ry;
                height = rh;
            }

            graphics.setColor  (component.getCaretColor());
            graphics.setXORMode(component.getBackground());
            width = (dotChar == '\n') ? 1 : graphics.getFontMetrics().charWidth(dotChar);
            if (isVisible()) {
                graphics.fillRect(rx, ry, width, rh);
            }
        }
    }
}