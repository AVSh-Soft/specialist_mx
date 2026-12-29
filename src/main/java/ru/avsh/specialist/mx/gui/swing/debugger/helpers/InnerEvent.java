package ru.avsh.specialist.mx.gui.swing.debugger.helpers;

import ru.avsh.specialist.mx.gui.swing.debugger.types.EventType;

/**
 * Запись "Внутреннее событие".
 */
public record InnerEvent(EventType type, Object detail) {
}
