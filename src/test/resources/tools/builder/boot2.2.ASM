;------------------------------------------------------------------------------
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
;------------------------------------------------------------------------------
           ORG   0C000h

           LXI   SP,0FFA0h
           CALL  setswp   ;копия обработчика обмена с Cursor в 0FFC0h, A:=0
           XRA   A
           STA   sidlatch ;первая сторона
           CALL  cmdgo    ;команда 0 - RESTORE
           CALL  wtdone
           LXI   H,banner
           CALL  prstr    ;баннер "* AVSh *"
;rdsys - чтение системы двумя блоками: секторы 3..5 стороны 0 и секторы 1..4
;стороны 1; сбой чтения блока - fail1/fail2 (повтор чтения оставшихся секторов -
;rdmult возвращает недочитанный остаток в A).
rdsys:     LHLD  ADLDS    ;адрес расположения части CP/M в дополнительной странице
           MVI   A,03h    ;первый блок с 3 сектора и прочитать 3 сектора (секторы 3..5)
           STA   fdcsec
part1:     CALL  rdmult
           JNZ   fail1
           MVI   A,01h    ;вторая сторона и второй блок с 1 сектора
           STA   sidlatch
           STA   fdcsec
           MVI   A,04h    ;прочитать 4 сектора (секторы 1..4)
part2:     CALL  rdmult
           JNZ   fail2
           STA   sidlatch ;A=0 (успех): защёлка стороны - обратно первая
           STA   xopcode  ;код операции 0 (вывод символа на экран)
           MVI   A,1Fh    ;код стирания экрана
           STA   xdata
           CALL  swapin   ;обратиться к ПП Cursor
           LHLD  ADBIO    ;адрес входа BIOS - из ячейки параметров
           PCHL           ;Передача управления Bios CP/M-80.

banner:    DB    1Bh,59h,2Ch,59d,'* AVSh *',0h
retries:   DB    6h,6h ;остатки попыток чтения (блок 1, блок 2)
errmsg:    DB    7h,1Bh,59h,2Eh,54d,'loading error !!!',0h
clrmsg:    DB    7h,1Bh,59h,2Eh,54d,'                 ',0h

;setswp - копия обработчиков обмена swpcod (13 байтов) в 0FFC0h
setswp:    PUSH  H
           LXI   H,xpage
           LXI   D,swpcod
           MVI   C,swpcodend-swpcod
setlp:     LDAX  D
           MOV   M,A
           INX   H
           INX   D
           DCR   C
           JNZ   setlp
           POP   H
           RET

;Обработчики обмена (копируется в xpage = 0FFC0h): код операции -
;в 0FFFC, вход в Cursor; при возврате - сброс 0FFFDh и возврат в swapout.
swpcod:    STA   pagereg ; адрес вызова xpage = 0FFC0h
           JMP   cursor  ; обращение в Cursor (0D400h)
           XRA   A       ; сюда возвращается Cursor (retvec) = 0FFC6h
           STA   pageres
           JMP   swapout
swpcodend:

;swapin - переключение в основную страницу для обращения к Cursor:
;контекст (H,D,B,PSW) - в стек, старый SP запоминается в DE, SP:=0D2FFh,
;переход через 0FFC0h.
swapin:    PUSH  H
           PUSH  D
           PUSH  B
           PUSH  PSW
           LXI   H,0h
           DAD   SP
           XCHG
           LXI   SP,0D2FFh
           JMP   xpage

;swapout - обратный путь: SP восстанавливается из DE, контекст снимается.
swapout:   XCHG
           SPHL
           POP   PSW
           POP   B
           POP   D
           POP   H
           RET

;fail1/fail2 - сбой партии: декремент retries (retries+1h); не ноль - повтор чтения
;с оставшимся числом проходов (в A), ноль - giveup.
fail1:     MOV   C,A
           LDA   retries
           DCR   A
           STA   retries
           MOV   A,C
           JNZ   part1
           JMP   giveup

fail2:     MOV   C,A
           LDA   retries+1h
           DCR   A
           STA   retries+1h
           MOV   A,C
           JNZ   part2
;giveup - попытки исчерпаны: сообщение и ожидание клавиши (waitkey): FFh - нет
;нажатия, ESC - toramfos, иная клавиша - очистка строки, попытки:=6,6 и
;рестарт чтения.
giveup:    LXI   H,errmsg
           CALL  prstr
           ADI   2h      ;код операции 2 (опрос нажатой клавиши)
           STA   xopcode
waitkey:   CALL  swapin
           LDA   xdata
           CPI   1Bh     ;ESC - возврат в RAMFOS
           JZ    toramfos
           CPI   0FFh    ;0FFh - клавиша не нажата, ждем
           JZ    waitkey
           LXI   H,clrmsg
           CALL  prstr
           LXI   H,606h  ;восстанавливаем число попыток
           SHLD  retries ;попытки:=6,6
           JMP   rdsys

;toramfos - уход в RAMFOS: копирование ramcold в окно обмена
;между страницами памяти, обращение к ramcold - холодный
;запуск RAMFOS.
toramfos:  LHLD  ramcold
           SHLD  adrmimi
           LHLD  ramcold+2
           SHLD  adrmimi+2
           LXI   H,0h    ;в ROM-диске с адреса 0
           MVI   A,80h   ;для открытия ROM-диска бит D7=1
           JMP   adrmimi ;Холодный старт RAMFOS

;4-х байтовая микропрограмма, размещаемая в окне обмена между
;страницами памяти с адреса adrmimi = 0FFD0h. Переносится ровно 4 байта
;(LHLD/SHLD в toramfos) - рост выше обрезал бы микропрограмму без ошибки сборки
ramcold:   STA   pagerom
           PCHL

;prstr - печать NUL-строки (адрес в HL) через обмен: код режима в
;xopcode, символы по одному в xdata (через ПП Cursor).
prstr:     XRA   A ;код операции 0 - вывод символа на экран
           STA   xopcode
prchar:    MOV   A,M
           ORA   A
           RZ
           STA   xdata
           CALL  swapin
           INX   H
           JMP   prchar

;cmdgo - выдать команду (A) и дождаться взведения BUSY (бит 0 статуса);
cmdgo:     STA   fdccsr
wtbusy:    LDA   fdccsr
           RRC
           JNC   wtbusy
           RET

;wtdone - дождаться окончания команды (BUSY=0).
wtdone:    LDA   fdccsr
           RRC
           JC    wtdone
           RET

;rdmult - мультисекторное чтение ВГ93 (команда 94h): A - число проходов по
;400h байтов (поток из порта данных в [HL]); ошибка (маска 18h) - rderr;
;выход: A - недочитанный остаток проходов, 0 - успех.
rdmult:    PUSH  PSW
           LXI   B,fdcdata
           LXI   D,400h
           MVI   A,94h
           CALL  cmdgo
rdloop:    STA   cpuhold
           LDAX  B
           MOV   M,A
           INX   H
           DCX   D
           MOV   A,D
           ORA   E
           JNZ   rdloop
           MVI   A,0Fh
rdpause:   DCR   A ;короткая пауза перед опросом статуса
           JNZ   rdpause
           LDA   fdccsr
           ANI   18h
           LXI   D,400h
           JNZ   rderr
           POP   PSW
           DCR   A
           PUSH  PSW
           JNZ   rdloop
;rddone - общий выход: Force Interrupt (0D8h); возврат - A: остаток
;проходов, 0 - успех.
rddone:    MVI   A,0D8h
           STA   fdccsr
           CALL  wtdone
           POP   PSW
           RET

;rderr - откат HL на длину прохода и завершение чтения (переход в rddone).
rderr:     MOV   A,L
           SUB   E
           MOV   L,A
           MOV   A,H
           SBB   D
           MOV   H,A
           POP   PSW
           ORA   A
           PUSH  PSW
           JMP   rddone

cursor:    EQU   0D400h ;Вектор в ПП Cursor.

xpage:     EQU   0FFC0h ;Обмен между страницами.
adrmimi:   EQU   0FFD0h ;Начало размещения ramcold
xopcode:   EQU   0FFDEh ;Код операции(0-3).
xdata:     EQU   0FFDFh ;Входные/выходные данные.

;Порты контроллера НГМД (ВГ93):
fdccsr:    EQU   0FFE8h
fdctrk:    EQU   0FFE9h
fdcsec:    EQU   0FFEAh
fdcdata:   EQU   0FFEBh

;Дополнительные порты контроллера НГМД:
cpuhold:   EQU   0FFF0h
denlatch:  EQU   0FFF1h
sidlatch:  EQU   0FFF2h
drvlatch:  EQU   0FFF3h

;Порт выключения (закрытие) страниц RAM/ROM-дисков
pagereg:   EQU   0FFFCh
;Порт открытия страницы RAM-диска:
;бит D7=0, а битами D0...D2 задают номер страницы
pageres:   EQU   0FFFDh
;Порт открытия страницы ROM-диска (бит D7=1)
pagerom:   EQU   0FFFEh

;Связка для CpmImageBuilder: байты образа со смещения OFSLD ложатся
;линейно в дополнительную страницу с адреса ADLDS, поэтому смещение
;биоса в образе = ADBIO - (ADLDS - OFSLD).
;Параметры ступени. Дефолты соответствуют текущей раскладке системы;
;CpmImageBuilder подставляет адрес входа собранного биоса.
ADBIO:     DW    0DA00h ;адрес входа BIOS (= начало биоса)
ADLDS:     DW    0CB00h ;адрес размещения части CP/M в дополнительной странице
OFSLD:     DW    0800h  ;смещение в образе первого байта читаемой системы