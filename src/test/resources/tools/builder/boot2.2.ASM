          ORG   0C000h
; Загрузчик, работающий в дополнительной странице.
; Третья ступень загрузки CP/M *AVSh*. Входит из boot2.1 (перекачан в
; 0C000h дополнительной страницы). Через обменные точки 0FFC0h
; (swapin/swapout) пользуется сервисами основной страницы - печать и
; клавиатура; стек связи - 0D2FFh. Читает систему CP/M многозаписными
; чтениями ВГ93 (команда 94h): две партии - секторы 3..5 стороны 0
; (3 прохода по 400h) и секторы 1..4 стороны 1 (4 прохода); байты
; образа со смещения 0800h ложатся линейно в дополнительную страницу
; с 0CB00h. Ошибки чтения (маска 18h) откатывают HL на длину прохода
; и закрываются Force Interrupt 0D8h; попытки retries/retries+1h по 6; при
; исчерпании - "loading error !!!", ESC уводит в RAMFOS (метка toramfos).
; Конец работы - передача управления BIOS по ячейке ADBIO (PCHL).
; Связь с парой байтов загрузчика: байты 36h 37h из окна загрузчика
; ложутся на 0D6FEh/0D6FFh; для CP/M по адресу 0D6FFh должен стоять
; ноль - это восстанавливает сам BIOS (метка d09, K6E).
          LXI   SP,0FFA0h
          CALL  setswp ;копия обработчиков обмена в 0FFC0h, A:=0
          STA   SID    ;сторона - первая
          CALL  cmdgo  ;команда 0 - RESTORE
          CALL  wtdone
          XCHG
          LXI   H,banner
          CALL  prstr  ;баннер "* AVSh *"
          XCHG
;rdsys - чтение системы двумя партиями: секторы 3..5 стороны 0 и
;секторы 1..4 стороны 1; сбой партии - fail1/fail2 (повтор с оставшимся
;числом проходов - rdmult возвращает недочитанный остаток в A).
rdsys:    LXI   H,0CB00h ;приёмник первой партии в дополнительной странице
          MVI   A,03h    ;первый сектор партии
          STA   SEK
          MVI   A,03h    ;проходов - 3 (секторы 3..5)
part1:    CALL  rdmult
          JNZ   fail1
          MVI   A,0FFh   ;защёлка стороны - вторая поверхность
          STA   SID
          MVI   A,01h    ;первый сектор второй партии
          STA   SEK
          MVI   A,04h    ;проходов - 4 (секторы 1..4)
part2:    CALL  rdmult
          JNZ   fail2
          STA   SID      ;A=0 (успех): защёлка стороны - обратно первая
          STA   0FFDEh   ;код операции обмена RAMFOS - 00
          MVI   A,1Fh
          STA   0FFDFh   ;данные обмена - 1Fh
          CALL  swapin   ;выполнить обмен в основной странице
          LHLD  ADBIO    ;адрес входа BIOS - из ячейки параметров
          PCHL           ;  Передача управления Bios CP/M.
banner:   DB    1Bh,59h,2Ch,59d,'* AVSh *',0h
retries:  DB    6h,6h    ;остатки попыток чтения (партия 1, партия 2)
errmsg:   DB    7h,1Bh,59h,2Eh,54d,'loading error !!!',0h
clrmsg:   DB    7h,1Bh,59h,2Eh,54d,'                 ',0h
;setswp - копия обработчиков обмена swpcod (13 байтов) в 0FFC0h; после неё
;A=0: SID и команда ВГ93 получают нули.
setswp:   PUSH  H
          LXI   H,0FFC0h
          LXI   D,swpcod
          MVI   C,13d
setlp:    LDAX  D
          MOV   M,A
          INX   H
          INX   D
          DCR   C
          JNZ   setlp
          POP   H
          XRA   A
          RET
;Обработчики обмена (копируются в 0FFC0h): прямой ход - регистр
;страницы 0FFFCh и переход в 0D400h основной страницы; обратный ход -
;сброс 0FFFDh и возврат (swapout).
swpcod:   STA   0FFFCh
          JMP   0D400h
          XRA   A
          STA   0FFFDh
          JMP   swapout
;swapin - переключение в основную страницу: контекст (H,D,B,PSW) - в стек,
;старый SP запоминается в DE, SP:=0D2FFh, переход через 0FFC0h.
;swapout - обратный путь: SP восстанавливается из DE, контекст снимается.
swapin:   PUSH  H
          PUSH  D
          PUSH  B
          PUSH  PSW
          LXI   H,0h
          DAD   SP
          XCHG
          LXI   SP,0D2FFh
          JMP   0FFC0h
swapout:  XCHG
          SPHL
          POP   PSW
          POP   B
          POP   D
          POP   H
          RET
;fail1/fail2 - сбой партии: декремент retries (retries+1h); не ноль - повтор партии
;с оставшимся числом проходов (в A), ноль - giveup.
fail1:    MOV   C,A
          LDA   retries
          DCR   A
          STA   retries
          MOV   A,C
          JNZ   part1
          JMP   giveup
fail2:    MOV   C,A
          LDA   retries+1h
          DCR   A
          STA   retries+1h
          MOV   A,C
          JNZ   part2
;giveup - попытки исчерпаны: сообщение и ожидание клавиши (waitkey): FFh - нет
;нажатия, ESC - toramfos, иная клавиша - очистка строки, попытки:=6,6 и
;рестарт чтения.
giveup:   LXI   H,errmsg
          CALL  prstr
          ADI   2h      ;код операции обмена "код клавиши"
          STA   0FFDEh
waitkey:  CALL  swapin
          LDA   0FFDFh
          CPI   1Bh
          JZ    toramfos
          CPI   0FFh
          JZ    waitkey
          LXI   H,clrmsg
          CALL  prstr
          LXI   H,606h
          SHLD  retries ;попытки:=6,6
          JMP   rdsys
;toramfos - уход в RAMFOS: адреса перехода 0FE32h/0E9FFh кладутся в
;0FFD0h..0FFD2h, затем HL=0, A=80h и прыжок через 0FFD0h.
toramfos: LXI   H,0FE32h
          SHLD  0FFD0h
          LXI   H,0E9FFh
          SHLD  0FFD2h
          LXI   H,0h
          MVI   A,80h
          JMP   0FFD0h
;prstr - печать NUL-строки (адрес в HL) через обмен: код режима в
;0FFDEh, символы по одному в 0FFDFh (swapin).
prstr:    XRA   A
          STA   0FFDEh
prchar:   MOV   A,M
          ORA   A
          RZ
          STA   0FFDFh
          CALL  swapin
          INX   H
          JMP   prchar
;cmdgo - выдать команду (A) и дождаться взведения BUSY (бит 0 статуса);
;wtdone - дождаться окончания команды (BUSY=0).
cmdgo:    STA   KOM
wtbusy:   LDA   KOM
          RRC
          JNC   wtbusy
          RET
wtdone:   LDA   KOM
          RRC
          JC    wtdone
          RET
;rdmult - многозаписное чтение ВГ93 (команда 94h): A - число проходов по
;400h байтов (поток из порта данных в [HL]); ошибка (маска 18h) - rderr;
;выход: A - недочитанный остаток проходов, 0 - успех.
rdmult:   PUSH  PSW
          LXI   B,0FFEBh
          LXI   D,400h
          MVI   A,94h
          CALL  cmdgo
rdloop:   STA   0FFF0h
          LDAX  B
          MOV   M,A
          INX   H
          DCX   D
          MOV   A,D
          ORA   E
          JNZ   rdloop
          MVI   A,0Fh
rdpause:  DCR   A ;короткая пауза перед опросом статуса
          JNZ   rdpause
          LDA   KOM
          ANI   18h
          LXI   D,400h
          JNZ   rderr
          POP   PSW
          DCR   A
          PUSH  PSW
          JNZ   rdloop
;rddone - общий выход: Force Interrupt (0D8h); возврат - A: остаток
;проходов, 0 - успех.
rddone:   POP   B
          MOV   A,B
          PUSH  PSW
          MVI   A,0D8h
          STA   KOM
          CALL  wtdone
          POP   PSW
          RET
;rderr - откат HL на длину прохода и завершение чтения (переход в rddone).
rderr:    PUSH  PSW
          MOV   A,L
          SUB   E
          MOV   L,A
          MOV   A,H
          SBB   D
          MOV   H,A
          POP   PSW
          JMP   rddone
;Параметры ступени. Дефолты соответствуют текущей раскладке системы;
;CpmImageBuilder подставляет адрес входа собранного биоса.
ADBIO:    DW    0DA00h ;адрес входа BIOS (= начало биоса)
ADLDS:    DW    0CB00h ;приёмник первой партии в дополнительной странице
OFSLD:    DW    0800h  ;смещение в образе первого байта читаемой системы
;Связка для CpmImageBuilder: байты образа со смещения OFSLD ложатся
;линейно в дополнительную страницу с адреса ADLDS, поэтому смещение
;биоса в образе = ADBIO - (ADLDS - OFSLD).
;Порты ВГ93 и защёлки:
KOM:      EQU   0FFE8h ;команда/статус ВГ93
SID:      EQU   0FFF2h ;защёлка стороны (бит 0)
SEK:      EQU   0FFEAh ;регистр сектора