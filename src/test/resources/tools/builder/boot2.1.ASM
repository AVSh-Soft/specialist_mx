          ORG   0E800h
;Ступень CP/M-80_loader V1.0  *AVSh*
; Вторая ступень загрузки CP/M. Читается boot1 (сектор 5h дорожки 1
; второй стороны) в буфер E800 основной страницы и получает управление
; через подмену вершины стека. Печатает баннер, перекачивает два
; приложенных бинарника по назначению и уходит в дополнительную
; страницу: Cursor - в основную (адрес в ADRCUR), Boot2.2 - в
; дополнительную (адрес в ADRBT2; запись байта - мониторной функцией
; 0F839h: адрес в HL, байт в C, номер страницы в A - биты D0..D2, D7=0).
; Оба бинарника лежат сразу за ячейками параметров (этикетка blob) -
; их вносит туда CpmImageBuilder. Адреса и размеры - четыре ячейки DW
; в хвосте кода; дефолты соответствуют текущей сборке, реальные
; значения CpmImageBuilder подставляет в копию исходника перед
; трансляцией.
          LXI   H,TXT
          CALL  0C818h ;баннер средствами монитора
;Перекачка Cursor в основную страницу (cpcursor): DE - источник (blob),
;HL - приёмник, BC - размер из ячейки LNCCUR.
          LXI   D,blob
          LHLD  LNCCUR
          MOV   B,H
          MOV   C,L
          LHLD  ADRCUR
cpcursor: LDAX  D
          MOV   M,A
          INX   D
          INX   H
          DCX   B
          MOV   A,B
          ORA   C
          JNZ   cpcursor
;Перекачка Boot2.2 в дополнительную страницу (cpboot22): источник -
;blob + размер Cursor, приёмник и размер - из ячеек ADRBT2/LNCBT2;
;приёмник запоминается в стеке для финального перехода.
          LXI   H,blob
          LDA   LNCCUR
          MOV   E,A
          LDA   LNCCUR+1h
          MOV   D,A
          DAD   D   ;HL := blob + размер Cursor
          XCHG      ;DE - источник Boot2.2
          LHLD  LNCBT2
          MOV   B,H
          MOV   C,L ;BC - размер Boot2.2
          LHLD  ADRBT2
          PUSH  H   ;приёмник запоминается в стеке для финального перехода
cpboot22: LDAX  D
          PUSH  B
          MOV   C,A
          XRA   A   ;страница 0 - дополнительная память
          CALL  0F839h
          POP   B
          INX   H
          INX   D
          DCX   B
          MOV   A,B
          ORA   C
          JNZ   cpboot22
;Точка обмена с RAMFOS: канал 0FFD0h получает адрес перехода 32AFh,
;0FFD2h - продолжение канала (FFDFh), 0FFD4h - режим E9h; выход -
;прыжок через 0FFD0h с HL := приёмник Boot2.2.
          LXI   H,32AFh
          SHLD  0FFD0h
          LXI   H,0FFFDh
          SHLD  0FFD2h
          MVI   A,0E9h
          STA   0FFD4h
          POP   H      ;HL := приёмник Boot2.2
          JMP   0FFD0h ;Передача управления на Boot2.2
TXT:      DB    7h,1Bh,59h,2Bh,52d,8Ah,'  CP/M-80_loader V1.0  ',8Ah,0h
;Параметры ступени. Дефолты соответствуют текущей сборке Cursor
;(149 байтов по адресу 0D400h) и Boot2.2 (393 байта по 0C000h).
ADRCUR:   DW    0D400h ;адрес размещения Cursor (основная страница)
ADRBT2:   DW    0C000h ;адрес размещения Boot2.2 (дополнительная страница)
LNCCUR:   DW    149d   ;размер Cursor
LNCBT2:   DW    393d   ;размер Boot2.2
;За ячейками CpmImageBuilder кладёт бинарники Cursor и Boot2.2.
blob: