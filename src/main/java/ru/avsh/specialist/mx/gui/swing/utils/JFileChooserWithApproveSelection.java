package ru.avsh.specialist.mx.gui.swing.utils;

import javax.swing.*;
import javax.swing.filechooser.FileFilter;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.io.File;
import java.io.Serial;

import static javax.swing.JOptionPane.*;

/**
 * JFileChooser с подтверждением перезаписи существующего файла.
 */
public class JFileChooserWithApproveSelection extends JFileChooser {
    @Serial
    private static final long serialVersionUID = -424819443418609065L;

    @Override
    public void approveSelection() {
        File selectedFile = getSelectedFile();
        if ((selectedFile != null) && (getDialogType() == SAVE_DIALOG)) {

            // 1. Проверяем, что у файла нет расширения
            final String fileName = selectedFile.getName();
            if (!fileName.contains(".")) {
                String ext = "";
                // Проверяем, выбран ли фильтр с расширениями
                final FileFilter currentFilter = getFileFilter();
                if (currentFilter instanceof FileNameExtensionFilter filter) {
                    final String[] extensions = filter.getExtensions();
                    if (extensions.length > 0) {
                        ext = extensions[0];
                    }
                }
                selectedFile = new File(selectedFile.getParentFile(), fileName + "." + ext);
                // Важно обновить файл в диалоге!
                setSelectedFile(selectedFile);
            }

            // 2. Теперь проверяем существование файла уже с учетом подставленного расширения
            if (selectedFile.exists()) {
                final int result = showConfirmDialog(this,
                        "Файл \"" + selectedFile.getName() + "\" уже существует. Перезаписать его?",
                        "Подтверждение перезаписи", YES_NO_OPTION, WARNING_MESSAGE);

                if (result != JOptionPane.YES_OPTION) {
                    // Отменяем закрытие диалога
                    return;
                }
            }
        }
        super.approveSelection();
    }
}
