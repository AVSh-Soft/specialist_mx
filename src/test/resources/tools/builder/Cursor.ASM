          ORG   0D400h
;Обработчики псевдокурсора RAMFOS  *AVSh*
; Кладётся в основную страницу на 0D400h ступенью boot2.1; входит через
; точку обмена страниц 0FFC0h (обработчики ZD0 boot2.2 уходят сюда -
; JMP 0D400h). Операция задаётся в 0FFDEh (xopcode), данные - в 0FFDFh
; (xdata); возврат - JMP retvec (0FFC6h). Операции: 00 - вывод на экран,
; 01 - опрос нажатия, 02 - код клавиши, 03 - перестановка
; псевдокурсора. Мониторные вызовы: 0C80Fh - символ на экран,
; 0C81Bh - ввод кода клавиши (FFh - нет нажатия), 0C81Eh - запрос
; курсора (H - строка, L - позиция).
          LDA   xopcode  ;0FFDEh
          ORA   A
          JZ    opvideo  ;00 - операция над экраном.
          DCR   A
          JZ    keypress ;01 - опрос нажатия клавиш.
          DCR   A
          JZ    keycode  ;02 - код клавиши.
          PUSH  D        ;03 - перестановка псевдокурсора.
          CALL  0C81Eh   ;запрос курсора: H - строка, L - позиция
          MOV   A,L
          ADD   A
          ADD   L        ;позиция * 3
          MOV   L,H
          MVI   H,8Fh
;Адресная арифметика знакомества по (строка,позиция) с учётом
;раскладки экрана: быстрое умножение сдвигами - у i8080 нет команды
;умножения.
rowloop:  INR   H
          SUI   04h
          JNC   rowloop
          XCHG
          LXI   H,0FCh
colloop:  DAD   H
          DAD   H
          INR   A
          JNZ   colloop
          XCHG
          MOV   A,L
          ADD   A
          ADD   A
          ADD   L
          ADD   A
          INR   A
          MOV   L,A
          MVI   B,08h
;Рисование курсора: инверсия пары байтов в восьми соседних позициях.
drawloop: MOV   A,D
          XRA   M
          MOV   M,A
          INR   H
          MOV   A,E
          XRA   M
          MOV   M,A
          DCR   H
          INR   L
          DCR   B
          JNZ   drawloop
          POP   D
          JMP   retvec ;0FFC6h
;keypress - опрос нажатия клавиш: ответ в xdata (0FFDFh), 0 - нет нажатия.
keypress: MVI   A,82h
          STA   0FFE3h
          XRA   A
          STA   0FFE0h
          LDA   0C62Dh
          ANI   40h
          STA   0FFE2h
          LDA   0FFE1h
          ANI   0FCh
          CPI   0FCh
          MVI   A,0h
          JZ    reply
          DCR   A
;reply - ответ на операцию и возврат в точку обмена.
reply:    STA   xdata  ;0FFDFh
          JMP   retvec ;0FFC6h
;keycode - код клавиши: опрос 0C81Bh; нет нажатия (FFh) - отдать как есть,
;иначе скорректировать код (РУС/LAT) и вернуть в xdata.
keycode:  CALL  0C81Bh
          MOV   C,A
          LDA   0FFE1h
          ANI   2h
          MOV   A,C
          JNZ   reply
          CPI   7Fh
          JC    reply
          CPI   87h
          JNC   reply
          INR   A
          ANI   7Fh
          JMP   reply
;opvideo - вывод на экран: код 7Fh печатается как 8Ah, остальное - как есть.
opvideo:  LDA   xdata  ;0FFDFh
          CPI   7Fh
          JNZ   putchar
          MVI   A,8Ah
putchar:  CALL  0C80Fh
          JMP   retvec ;0FFC6h
retvec:   EQU   0FFC6h ;-Вектор возврата.
xopcode:  EQU   0FFDEh ;-Признак операции.
xdata:    EQU   0FFDFh ;-Входные/выходные данные.
          END