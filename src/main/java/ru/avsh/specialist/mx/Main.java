package ru.avsh.specialist.mx;

import javafx.application.Application;
import ru.avsh.specialist.mx.gui.SpMxApplication;

/**
 * Главный класс для запуска.
 */
public class Main {
    public static void main(String[] args) {
        System.setProperty("glass.win.uiScale", "100%");
        System.setProperty("sun.java2d.uiScale", "1.0"); // если используется Swing
        Application.launch(SpMxApplication.class, args);
    }
}
