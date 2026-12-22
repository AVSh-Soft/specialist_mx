;-----------------------------------------------------------------------------
; DSP3 v3.15 - экранный драйвер CP/M для "Специалиста MX": вывод VT52, режимы
; 64 и 80 символов, псевдокурсор. Оригинал - программа AVSh, 1996 (файлы
; CPM_DSP_v3.14); номер поднят, чтобы не путать сборку с авторской 3.14.
; Отличия от оригинала сознательные (тело короче на 444 байта):
;   - убрана эхо-печать для МС6307 (0FFF4h..0FFF7h, темп - таймер 0FFECh/0FFEFh);
;   - трамплины окна обмена собираются из шаблонов tplRead/tplWrite/tplRamfos;
;   - ходы режима 80 переписаны по RAMFOS (moveByCode); забой 7Fh вместо
;     подмены 8Ah; добавлены коды 14h/16h и подпись 'DSP315' в хвосте тела.
; Трансляция и побайтная сверка с эталоном - Dsp3SelfTest; расхождение
; принимается снимком только после живой приёмки владельца. Правки
; поведения - по одному на сборку, приёмка только живым прогоном.
;-----------------------------------------------------------------------------
; Используемые ПП RAMFOS (docs/spmx/Ramfos.txt, таблица системных ПП):
;   0C09h - код из C на экран;  0C0Fh - код из A на экран;
;   0C15h - байт из A в hex;    0C18h - строка из (HL) до нулевого байта;
;   0C1Bh - код нажатой клавиши;0C1Eh - запрос курсора: H - строка,
;                               L - позиция в строке;
;   0C36h - ввод командной строки;             0C39h - строка -> hex;
;   0C3Ch - установка курсора;   0C48h - звук таймером;
;   0C4Eh - полное стирание экрана.
; --- SUPER CP/M-80 драйвер для "Специалист_MX" ---
              ORG   0D3FDh

iniVec:       JMP   doInit ; Вектор инициализации при загрузке драйвера.
; --- CPM <--- вектор вызова для Bios CP/M ---
CPM:          LDA   opSel ;0FFDEh
              ORA   A
              JZ    opPutChar ;00-символ на экран.
              DCR   A
              JZ    opKeyHeld ;01-опрос нажатия клавиш.
              DCR   A
              JZ    opKeyCode ;02-код клавиши.
curCall:      CALL  caret64
              JMP   biosRet

;Псевдокурсор 64 колонок: запрос позиции у ROM (C1E), расчёт адреса
;знака, XOR восьми пиксельных строк, смена защёлки caretOn.
caret64:      PUSH  D ;03-курсор для 64.
              CALL  C1E
              MOV   A,L
              ADD   A
              ADD   L
              MOV   L,H
              MVI   H,8Fh
;H от 8Fh: +1 на каждый полный 4 в A, где A = колонка*3.
pgAddrLp:     INR   H
              SUI   04h
              JNC   pgAddrLp
              XCHG
              LXI   H,0FCh
;Шаг по 1F8h (0FCh, дважды), пока A не обнулится.
rowAddrLp:    DAD   H
              DAD   H
              INR   A
              JNZ   rowAddrLp
              XCHG
              MOV   A,L
              ADD   A
              ADD   A
              ADD   L
              ADD   A
              INR   A
              MOV   L,A
              MVI   B,8h
;Восемь байт знака инвертируются парами D,E.
xorCellLp:    MOV   A,D
              XRA   M
              MOV   M,A
              INR   H
              MOV   A,E
              XRA   M
              MOV   M,A
              DCR   H
              INR   L
              DCR   B
              JNZ   xorCellLp
              LDA   caretOn
              CMA
              STA   caretOn
              POP   D
              RET

;Перехват ПП вывода ROM (ставится в вектор T09 при инициализации):
;сохранить регистры, снять псевдокурсор, отдать код в outJump.
romHook:      PUSH  PSW
              PUSH  H
              PUSH  D
              PUSH  B
              CALL  clrCaret
              POP   B
              PUSH  B
              MOV   A,C
outJump:      CALL  outVt52
              POP   B
              POP   D
              POP   H
              POP   PSW
              RET

opKeyHeld:    CALL  keyHeld
;Записать ответ в ячейку данных и выйти в биос CP/M.
retStatus:    STA   dataCell ;0FFDFh
              JMP   biosRet ;0FFC6h

opKeyCode:    CALL  keyCode
              JMP   retStatus

opPutChar:    CALL  clrCaret
              LDA   dataCell
              CPI   7Fh
              JZ    Del
outDisp:      CALL  outVt52
              JMP   biosRet

;Снять псевдокурсор, если он нарисован (защелка caretOn).
clrCaret:     LDA   caretOn
              ORA   A
curCond:      CNZ   caret64
              RET

;DEL (7Fh) - забой: ход влево, пробел, снова влево - курсор остаётся в
;затёртой клетке. В 64 колонках собирается служебными кодами ROM (на 7Fh тот
;печатает пустую клетку вместо хода), в 80 - по состоянию движка (dl8).
;В нулевой позиции ничего. DE сохранён - контракт ПП 0D400h (вершина стека
;вызывающего), поэтому вызовы ROM обёрнуты в стек.
Del:          PUSH  D
              LDA   is80
              ORA   A
              JNZ   dl8
              CALL  C1E
              MOV   A,L
              ORA   A
              JZ    delEnd
              MVI   C,8h
              CALL  C09
              MVI   C,20h
              CALL  C09
              MVI   C,8h
              CALL  C09
delEnd:       POP   D
              JMP   biosRet
;В режиме 80 хода влево у движка нет: 08h в disp80 не сравнивается и доходит
;до drawGlyph как сдвиг позиции (авторский набор 08h,20h,08h внутри диспетчера
;хода не даёт). Забой - по состоянию движка: колонка - младший байт col80,
;адрес клетки - cellAddr; пробел идёт трактом ctlOut, а после вывода движок
;сам возвращает колонку вправо (savePos) - отсюда второе уменьшение. DE
;сохранён выше, нулевая колонка не трогается.
dl8:          LHLD  col80
              MOV   A,L
              ORA   A
              JZ    delEnd
              DCR   L
              SHLD  col80
              MVI   C,20h
              CALL  ctlOut
              LHLD  col80
              DCR   L
              SHLD  col80
              POP   D
              JMP   biosRet

;Инициализация: баннер, снимок признака КОИ, перехват ПП вывода ROM (вектор
;T09), перевод биоса на полный кадр в 25 строк, возврат в загрузчик через окно
;обмена.
doInit:       XRA   A
              STA   caretOn
              LXI   H,msgBanner
              CALL  C18
              LDA   koiFlag
              STA   koiOld
              LXI   H,0F0FAh
              SHLD  romFrameLim
              LXI   H,romHook
              SHLD  T09+1h
              JMP   tramp ; Вектор возврата в загрузчик - его трамплин в окне

;Защелка: псевдокурсор нарисован. Общая для режимов 64 и 80.
caretOn:      DB    0h
;Прежнее значение признака КОИ (0C62Ch).
koiOld:       DB    0h

msgBanner:    DB    8Ah,90h,' Specialist_MX screen driver  ',0Eh,'  '
              DB    8Ah,' <F8> ',8Ah,'  * AVSh *  1996  V3.15',8Ah,0h

; --- Резидентный вызов программы ---
keyHeld:      MVI   A,82h
              STA   kbdr
              XRA   A
              STA   kbda
              LDA   rllatch
              ANI   40h
              STA   kbdc
              LDA   kbdb
              ANI   0FCh
              CPI   0FCh
              MVI   A,0h
              JZ    heldDone
              DCR   A
heldDone:     PUSH  PSW
;Общий выход опроса: по значению в menuCmd открывается меню драйвера,
;смена КОИ печатается уведомлением, код клавиши берётся из стека.
keyRet:       LDA   menuCmd
              CPI   31h
              JZ    openMenu
              LDA   koiOld
              MOV   C,A
              LDA   koiFlag
              CMP   C
              STA   koiOld
              CNZ   showKoi
              POP   PSW
              RET

;Код клавиши: опрос ROM, эхо отданного Ctrl-кода, клетка F11 (замена Ctrl в KOI-8),
;коррекция Shift-кодов и подмена ходовых кодов (пункт key).
keyCode:      CALL  C1B                 ;код до разбора - так видел его оригинал
              PUSH  PSW
              LDA   ctrlEcho            ;эхо переспрашивается биосом в kbdelay,
              ORA   A                   ;чужой ответ он выбрасывает (rptmiss)
              JZ    f11Scan
              MOV   C,A                 ;C - отданный Ctrl-код
              LDA   ctrlRaw
              MOV   B,A                 ;B - сырой код клавиши-пары
              POP   PSW                 ;сырой ответ этого вызова
              CMP   B
              JNZ   f11NoEcho
              MOV   A,C                 ;клавиша ещё прижата - подтверждаем код
              RET

f11NoEcho:    MOV   C,A                 ;клавиша сменилась - эхо снято
              XRA   A
              STA   ctrlEcho
              STA   ctrlRaw
              MOV   A,C
              PUSH  PSW                 ;ответ - обратно на стек
              JMP   f11Scan

f11Scan:      CALL  f11Cell
              JZ    f11Held             ;нажата F11
              XRA   A
              STA   f11Busy             ;клетка отпущена - снова ждём фронт
              LDA   kbdb
              ANI   2h
              JZ    stripCtrl           ;НР - штатный Ctrl режима KOI-7
              LDA   edRemap
              ORA   A
              JNZ   edDispatch
              JMP   keyRet              ;код как есть

;Надпись о текущем КОИ в правом верхнем углу.
showKoi:      ORA   A
              JNZ   showKoi7
              LXI   H,msgKoi8
              CALL  printLine
              RET

showKoi7:     LXI   H,msgKoi7
              CALL  printLine
              RET

msgKoi8:      DB    90h,1Bh,59h,38h,3Ah,8Ah,' ',0Eh,' KOI-8 ',1Dh,' ',8Ah,0h
msgKoi7:      DB    90h,1Bh,59h,38h,3Ah,8Ah,' ',0Eh,' KOI-7 ',1Dh,' ',8Ah,0h

; --- Обработка кл. курсора в редакторах ---
edRemap:      DB    0h

;Пункт key: подмена ходов - 08h->13h, 18h->04h, 19h->05h, 1Ah->18h.
edDispatch:   POP   PSW
              PUSH  PSW
              CPI   8h
              JZ    edLeft
              CPI   18h
              JZ    edRight
              CPI   19h
              JZ    edUp
              CPI   1Ah
              JZ    edDown
              JMP   keyRet

edLeft:       MVI   A,13h
              JMP   edStore

edRight:      MVI   A,4h
              JMP   edStore

edUp:         MVI   A,5h
              JMP   edStore

edDown:       MVI   A,18h
edStore:      SHLD  argSwap
              POP   H
              MOV   H,A
              PUSH  H
              LHLD  argSwap
              JMP   keyRet


;outSaved хранит адрес, стоявший под джампом outDisp до установки
;обработчика; сам outDisp - джамп (см. переключатель 64/80).
outSaved:     JMP   0h

;Печать строки из (HL): кадр движка сохраняется в буфер frameBuf,
;строка выводится ROM, кадр возвращается - вывод ROM по нему пишет.
printLine:    CALL  saveFrame
              CALL  C18
              CALL  beep
              CALL  loadFrame
              RET

; --- Обработка кодов терминала VT52 ---
outVt52:      PUSH  D
              MOV   C,A
              LDA   escSeen
              ORA   A
              JNZ   escRecv
              MOV   A,C
              CPI   1Bh
              JZ    escArm
sendExit:     CALL  C09
              POP   D
              RET

escArm:       MVI   A,0FFh
              STA   escSeen
              MVI   A,1h
setSkip:      STA   escSkip
              POP   D
              RET

;Идет прием последовательности ESC.
escSeen:      DB    0h
;Сколько байт параметра проглотить (пункты ESC F и ESC M).
escSkip:      DB    0h
;Сколько байт координаты осталось принять (ESC Y).
locLeft:      DB    0h
;Строка-байт первой координаты ESC Y (бывшая ячейка автора, не читалась).
locRow:       DB    0h

;Второй байт ESC: позиционирование, ходы, очистка, прокрутки,
;проглатывание параметров (escSkip).
escRecv:      LDA   locLeft
              ORA   A
              JNZ   locCount
              MOV   A,C
              CPI   59h
              JZ    armLocate
              CPI   41h
              JZ    vtUp64
              CPI   42h
              JZ    vtDn64
              CPI   43h
              JZ    vtRt64
              CPI   44h
              JZ    vtLf64
              CPI   45h
              JZ    vtCls64
              CPI   48h
              JZ    vtHome64
              CPI   4Ah
              JZ    clsBelow64
              CPI   4Bh
              JZ    clsRight64
              CPI   46h
              JZ    escParam2
              CPI   4Dh
              JZ    escParam1
              CPI   53h
              JZ    vtDnScr64
              CPI   54h
              JZ    vtUpScr64
              LDA   escSkip
              DCR   A
              STA   escSkip
              JZ    escEnd
              POP   D
              RET

;ESC Y: координаты в ROM не идут - курсор ставит сам драйвер вызовом C3C,
;и пара RAMFOS после позиционирования не лагает (замер T5 - квадрат в 3/63).
armLocate:    MVI   A,2h
              STA   locLeft
              POP   D
              RET

locCount:     DCR   A
              STA   locLeft
              MOV   A,C
              JZ    locCoord
              STA   locRow ;первая координата - строка
              POP   D
              RET

;Вторая координата. Обе зажимаются: строка-байт до 38h, колонка-байт до 5Fh;
;затем курсор ставится своей парой (H - строка, L - колонка).
locCoord:     MOV   A,C
              CPI   60h
              JC    locColOk
              MVI   C,5Fh
locColOk:     LDA   locRow
              CPI   39h
              JC    locRowOk
              MVI   A,38h
locRowOk:     SUI   20h
              MOV   H,A
              MOV   A,C
              SUI   20h
              MOV   L,A
              CALL  C3C
              JMP   escEnd
;Отдать ROM код из C и закончить разбор ESC.
sendCode:     CALL  C09
escEnd:       XRA   A
              STA   escSeen
              POP   D
              RET

;Подмена ходов: коды RAMFOS вместо букв VT52 (docs/spmx/Ramfos.txt, п. 3.3).
;По VT52 у границ кадра ход глотается: 19h у нулевой строки сдвинул бы экран
;вниз, 1Ah у нижней увёл бы в начало строки со скроллом, 18h на 63-й колонке
;не двигал бы ничего. После исполненного 19h пара RAMFOS теряет колонку -
;она ставится обратно своей (печать колонку при этом сохраняет, замер T2).
vtUp64:       CALL  C1E
              MOV   A,H
              ORA   A
              JZ    escEnd ;нулевой строкой выше не идти
              PUSH  H
              MVI   C,19h
              CALL  C09
              POP   H
              DCR   H ;строкой выше, колонка та же
              CALL  C3C
              JMP   escEnd

vtDn64:       CALL  C1E
              MOV   A,H
              CPI   24d
              JZ    escEnd ;с нижней строки вниз не идти
              MVI   C,1Ah
              JMP   sendCode

vtRt64:       CALL  C1E
              MOV   A,L
              CPI   63d
              JZ    escEnd ;от правого края вправо не идти
              MVI   C,18h
              JMP   sendCode

vtLf64:       MVI   C,8h
              JMP   sendCode

vtHome64:     MVI   C,0Ch
              JMP   sendCode

vtDnScr64:    MVI   C,91h
              JMP   sendCode

vtUpScr64:    CALL  C1E
              MOV   A,H
              ORA   A
              JZ    escEnd
              PUSH  H
              DCR   H
              CALL  C3C
              MVI   C,9Ah
              CALL  C09
              POP   H
              CALL  C3C
              JMP   escEnd

escParam2:    MVI   A,2h
              JMP   setSkip

escParam1:    MVI   A,1h
              JMP   setSkip

;ESC E: очистка экрана кодом RAMFOS 1Fh.
vtCls64:      MVI   C,1Fh
              JMP   sendCode

;ESC J: заполнить пробелами всё ниже строки курсора.
clsBelow64:   CALL  C1E
              INR   H
              MOV   A,H
              MVI   H,8Fh
              MVI   B,30h
              CALL  fillBelow
              JMP   escEnd

;Заполнение константой цвета фона (bgColor) постранично, минуя ROM.
fillBelow:    MOV   L,A
              ADD   A
              ADD   A
              ADD   L
              ADD   A
              MOV   L,A
              MOV   C,A
              LDA   bgColor
fbPageLp:     INR   H
              MOV   L,C
fbByteLp:     MOV   M,A
              INR   L
              JNZ   fbByteLp
              DCR   B
              JNZ   fbPageLp
              RET

;ESC K: добить строку пробелами до 64 колонок и вернуть позицию.
clsRight64:   CALL  C1E
              PUSH  H
              MVI   A,64d
              SUB   L
              MVI   C,20h
tailSpLp:     CALL  C09
              DCR   A
              JNZ   tailSpLp
              POP   H
              CALL  C3C
              JMP   escEnd

; --- Коррекция последовательностей Ctrl+..(^..) ---
stripCtrl:    POP   PSW
              PUSH  PSW
              CPI   80h ;ниже 80h отдать как есть (в т.ч. 7Fh)
              JC    keyRet
              CPI   87h ;код >= 87h отдать как есть
              JNC   keyRet
              SHLD  argSwap
              POP   H
              INR   H
              MOV   A,H
              ANI   7Fh
              MOV   H,A
              PUSH  H
              LHLD  argSwap
              JMP   keyRet

;Переноска A: код сохраняется на время правки H в стеке.
argSwap:      DW    0h

; --- Клавиша F11 - замена Ctrl (КОИ-8 и КОИ-7) ---
;Тап F11 - протяжный сигнал, вторая клавиша даёт Ctrl-код. Отмена -
;таймаут (f11Time) или повторное нажатие F11; во время ожидания операция 1
;не вызывается и псевдокурсор стоит - индикация. DE не трогать: вершина
;стека вызывающего (curscall/cursret).

;Выборка клетки F11 (строка A7, бит 2); A = 0, если клавиша нажата.
f11Cell:      MVI   A,82h
              STA   kbdr
              MVI   A,7Fh
              STA   kbda
              LDA   rllatch
              ANI   40h
              ORI   0Fh
              STA   kbdc
              LDA   kbdb
              ANI   4h
              RET

;Фронт F11: сигнал и вход в ожидание; удержание - молча.
f11Held:      LDA   f11Busy
              ORA   A
              JNZ   f11None             ;удержание после сигнала - "клавиши нет"
              CALL  beep
              XRA   A
              STA   f11Rel              ;после сигнала клетку ещё не отпускали
              MVI   A,0ffh
              STA   f11Busy
              LXI   B,f11Time           ;счётчик ожидания пары
f11Poll:      CALL  C1B
              CPI   0ffh                ;FFh - "клавиши нет", иначе - ответ ПП
              JZ    f11Free
              PUSH  PSW                 ;сырой код - в стек
              ANI   1Fh
              JNZ   f11Pair
              POP   PSW                 ;нулевые пять разрядов - не пара
              CALL  f11Cell             ;это клетка F11?
              JZ    f11Again
f11Free:      MVI   A,0ffh              ;клетку отпускали - помнить
              STA   f11Rel
f11Age:       DCX   B
              MOV   A,B
              ORA   C
              JNZ   f11Poll
              JMP   f11None             ;таймаут - снятие ожидания
f11Again:     LDA   f11Rel              ;F11 прижата: отпускали ли?
              ORA   A
              JNZ   f11None             ;отпускали - второй фронт, отмена
              JMP   f11Age              ;нет - удержание первого нажатия
f11None:      POP   PSW                 ;для биоса клавиши нет
              MVI   A,0ffh
              RET

;Пара отдаётся эхом: биос переспрашивает код, пока клавиша прижата.
f11Pair:      STA   ctrlEcho            ;замаскированный код пары
              POP   PSW                 ;сырой код этой итерации
              STA   ctrlRaw
              POP   PSW                 ;сырой ответ, положенный при входе keyCode
              LDA   ctrlEcho            ;отданный код - в A после снятий
              RET

;f11Busy - сигнал прозвучал; f11Rel - клетку отпускали (второй фронт).
f11Busy:      DB    0h
f11Rel:       DB    0h
;Эхо отданного Ctrl-кода и код его клавиши.
ctrlEcho:     DB    0h
ctrlRaw:      DB    0h
;Таймаут ожидания пары, в опросах ПП 0C81B: около секунды на штатной частоте.
f11Time:      EQU   6000d

; --- Программа диалога с пользователем ---
openMenu:     MVI   A,30h
              STA   menuCmd
              PUSH  H
              CALL  saveFrame
              LHLD  bgColor
              SHLD  savedBg
              LDA   koiFlag
              STA   savedKoi
              XRA   A
              STA   koiFlag
;Список пунктов: активный помечается инверсной плашкой.
menu:         LXI   H,msgTitle
              CALL  C18
              LDA   is80
              PUSH  PSW
              CMA
              ORA   A
              LXI   H,msgIt64
              CALL  printItem
              POP   PSW
              ORA   A
              LXI   H,msgIt80
              CALL  printItem
              LDA   edRemap
              ORA   A
              LXI   H,msgItKey
              CALL  printItem
              LXI   H,msgFooter
              CALL  C18
;Клавиши меню: Tab - перенос блока, Esc - выход в RAMFOS, 1Fh -
;возврат в CP/M, F1/F2 - режим 64/80, F3 - пункт key.
menuKey:      CALL  C1B
              CPI   9h
              JZ    blockMove
              CPI   1Bh
              JZ    quitAsk
              CPI   1Fh
              JZ    menuQuit
              ORA   A
              JZ    use64
              DCR   A
              JZ    use80
              DCR   A
              JZ    toggleEd
              JMP   menuKey

invMark:      MVI   A,8Ah
              JMP   C0F

printSep:     LXI   H,msgSep
              JMP   C18

;Печать пункта с обрамляющей инверсной чертой.
printItem:    PUSH  PSW
              CZ    invMark
              CALL  C18
              POP   PSW
              CZ    invMark
              CALL  printSep
              RET

;F3: переключить подмену ходовых кодов.
toggleEd:     LDA   edRemap
              CMA
              STA   edRemap
;Возврат из меню: восстановить фон, КОИ и кадр движка, подать сигнал.
menuQuit:     CALL  loadFrame
              LHLD  savedBg
              SHLD  bgColor
              LDA   savedKoi
              STA   koiFlag
              CALL  beep
;Слив клавиш меню: пункты срабатывают по подгляженному коду (C1B) и сам код
;не потребляют - прижатая F1/F2/F3 иначе выходит из меню как обычная
;клавиша (биос кладёт её в kbbuf). Ждём отпускания кодов меню; посторонний
;код ожидание прекращает, чтобы не проглотить клавишу, набранную сразу
;после выхода. Esc сюда не доходит (quitRamfos без возврата), 1Fh биос
;и так выбрасывает (speckeys).
menuDrain:    CALL  C1B
              CPI   0FFh
              JZ    menuClean
              CPI   03h
              JC    menuDrain       ;F1/F2/F3 - 00h..02h
              CPI   08h
              JZ    menuDrain       ;читать чужую страницу
              CPI   09h
              JZ    menuDrain       ;Tab - перенос блока
              CPI   18h
              JZ    menuDrain       ;писать в чужую страницу
menuClean:    POP   H
              POP   PSW
              RET

;Сохраняемая на время меню пара цветов фона (bgColor).
savedBg:      DW    0h
;Сохраняемый признак КОИ на время меню.
savedKoi:     DB    0h

;Сохранить кадр движка 80 (frameLen байт от frameAdr) в буфер frameBuf,
;режим и позицию печати - их портит вывод ROM.
saveFrame:    PUSH  H
              PUSH  D
              PUSH  B
              CALL  clrCaret
              LXI   H,frameAdr
              LXI   D,frameBuf
              LXI   B,frameLen
svPageLp:     PUSH  H
svByteLp:     MOV   A,M
              STAX  D
              INX   H
              INX   D
              DCR   B
              JNZ   svByteLp
              MVI   B,0Ah
              POP   H
              INR   H
              DCR   C
              JNZ   svPageLp
              LDA   is80
              STA   savedMode
              INR   A
              LHLD  col80
              JZ    svPos
              CALL  C1E
svPos:        SHLD  savedPos
              POP   B
              POP   D
              POP   H
              RET

;Вернуть кадр из буфера frameBuf; при смене режима сообщить ROM
;о новой позиции (0C4Eh) и ограничить колонку шириной экрана.
loadFrame:    PUSH  H
              PUSH  D
              PUSH  B
              LXI   D,frameBuf
              LXI   H,frameAdr
              LXI   B,frameLen
ldPageLp:     PUSH  H
ldByteLp:     LDAX  D
              MOV   M,A
              INX   D
              INX   H
              DCR   B
              JNZ   ldByteLp
              MVI   B,0Ah
              POP   H
              INR   H
              DCR   C
              JNZ   ldPageLp
              LDA   is80
              MOV   C,A
              LDA   savedMode
              CMP   C
              JZ    ldPos
              CALL  C4E
ldPos:        LHLD  savedPos
              SHLD  col80
              INR   C
              JZ    ldPoke
              MOV   A,L
              CPI   40h
              JC    ldClip
              MVI   L,3Fh
ldClip:       CALL  C3C
ldPoke:       LXI   H,0F0FAh
              SHLD  romFrameLim
              POP   B
              POP   D
              POP   H
              RET

;Позиция печати, сохранённая на время вывода ROM.
savedPos:     DW    0h
;Режим 80 колонок на время вывода ROM.
savedMode:    DB    0h

; --- Программа переноса блока ---
;Пересылка байта идёт через трамплин в окне обмена 0FFD0h..0FFD7h. Каждый
;режим переносит туда свой шаблон (tplRead/tplWrite) словами по адресу tramp:
;STA 0FFFDh - страница из A, MOV M,C / MOV C,M - запись/чтение по HL,
;STA 0FFFCh - основная страница, RET.
blockMove:    LXI   H,msgBlock
              CALL  C18
;Клавиши переноса: 1Fh - в меню, 08h - читать из чужой страницы,
;18h - писать в неё же.
bmKey:        CALL  C1B
              CPI   1Fh
              JZ    menu
              CPI   8h
              JZ    moveRead
              CPI   18h
              JZ    moveWrite
              JMP   bmKey

moveRead:     LHLD  tplRead  ;пересылка читает из чужой страницы:
              SHLD  tramp    ;собрать под неё трамплин
              LHLD  tplRead+2h
              SHLD  tramp+2h
              LHLD  tplRead+4h
              SHLD  tramp+4h
              LHLD  tplRead+6h
              SHLD  tramp+6h
              PUSH  D
              PUSH  B
              CALL  askBlock
              MOV   A,C
              SUB   E
              MOV   C,A
              MOV   A,B
              SBB   D
              MOV   B,A
              INX   B
              XCHG
mrLoop:       XRA   A        ;A=0 - страница CP/M: по HL в ней читать
              PUSH  B
              CALL  tramp
              MOV   A,C
              POP   B
              STAX  D
              INX   H
              INX   D
              DCX   B
              MOV   A,B
              ORA   C
              JNZ   mrLoop
moveDone:     POP   B
              POP   D
              JMP   menuQuit

moveWrite:    LHLD  tplWrite ;пересылка пишет в чужую страницу:
              SHLD  tramp    ;собрать под неё трамплин
              LHLD  tplWrite+2h
              SHLD  tramp+2h
              LHLD  tplWrite+4h
              SHLD  tramp+4h
              LHLD  tplWrite+6h
              SHLD  tramp+6h
              PUSH  D
              PUSH  B
              CALL  askBlock
              MOV   A,C
              SUB   E
              MOV   C,A
              MOV   A,B
              SBB   D
              MOV   B,A
              INX   B
mwLoop:       PUSH  B
              LDAX  D
              MOV   C,A
              XRA   A         ;A=0 - страница CP/M: по HL в неё писать
              CALL  tramp
              POP   B
              INX   H
              INX   D
              DCX   B
              MOV   A,B
              ORA   C
              JNZ   mwLoop
              JMP   moveDone

;Запрос переноса: Начало, Конец, Куда - hex с подтверждением ВК/СТР.
askBlock:     XRA   A
              STA   keyLatch
              LXI   H,msgFrom
              CALL  C18
              CALL  readHexWord
              SHLD  fromAdr
              LXI   H,1810h
              CALL  C3C
              LXI   H,msgTo
              CALL  C18
              CALL  readHexWord
              SHLD  toAdr
              LXI   H,181Fh
              CALL  C3C
              LXI   H,msgDest
              CALL  C18
              CALL  readHexWord
              SHLD  destAdr
              LXI   H,182Dh
              CALL  C3C
              LXI   H,msgSure
              CALL  C18
              CALL  beep
;ВК - выполнить перенос, СТР - назад в меню.
askKeyLp:     CALL  C1B
              CPI   1Fh
              JZ    askBack
              CPI   0Dh
              JZ    setBounds
              JMP   askKeyLp

;Собрать адреса переноса: HL - куда, DE - начало, BC - конец.
setBounds:    LHLD  fromAdr
              MOV   E,L
              MOV   D,H
              LHLD  toAdr
              MOV   C,L
              MOV   B,H
              LHLD  destAdr
              RET

;Сигнал таймером (ПП 0C48h): DE - период, BC - длительность.
beep:         PUSH  D
              PUSH  B
              XRA   A
              LXI   D,0E00h
              LXI   B,1400h
              CALL  C48
              POP   B
              POP   D
              RET

numAbort:     POP   H
;Отмена ввода адреса: вернуть фон и перерисовать меню.
askBack:      POP   H
              POP   B
              POP   D
              LHLD  savedBg
              SHLD  bgColor
              JMP   menu

;Ввод hex-адреса: буфер в четыре знака через ПП 0C36h, перевод строки
;в число - 0C39h; отмена по 1Fh, при ошибке (Z) - повтор ввода.
readHexWord:  CALL  C1E
              SHLD  inpCur
hexRetry:     LHLD  inpCur
              CALL  C3C
              LXI   H,numBuf
              LXI   D,400h
              CALL  C36
              JZ    numAbort
              MVI   M,20h
              CALL  C39
              JZ    hexRetry
              PUSH  H
              LHLD  inpCur
              CALL  C3C
              POP   H
              MOV   A,H
              CALL  C15
              MOV   A,L
              CALL  C15
              MVI   A,20h
              CALL  C0F
              RET

inpCur:       DW    0h
numBuf:       DB    0h,0h,0h,0h,0h
fromAdr:      DW    0h
toAdr:        DW    0h
destAdr:      DW    0h
msgSure:      DB    ' Уверен ? (ВК/СТР)',8Ah,0h
msgFrom:      DB    8Ah,90h,' Начало : ',0h
msgTo:        DB    ' Конец : ',0h
msgDest:      DB    ' Куда : ',0h
msgQuitCpm:   DB    8Ah,90h,'  Выйти из CP/M ???  ',0Eh,' ',0h

; --- Выход в RAMFOS ---
quitAsk:      LXI   H,msgQuitCpm
              CALL  C18
              LXI   H,msgSure
              CALL  C18
              CALL  beep
quitKeyLp:    CALL  C1B
              CPI   1Fh
              JZ    menu
              CPI   0Dh
              JZ    quitRamfos
              JMP   quitKeyLp

quitRamfos:   MVI   A,1h
              STA   drvSel
              XRA   A
              STA   fdcCmd
              MVI   A,1Fh
;Короткая пауза перед опросом контроллера.
gapDelay:     DCR   A
              JNZ   gapDelay
;Ждать снятия занятости ВГ93 (бит 0 статуса привода).
waitBusy:     LDA   fdcCmd
              RRC
              JC    waitBusy
              XRA   A
              STA   drvSel
              STA   fdcCmd
;Переход в RAMFOS тем же способом: в окно переносится tplRamfos, он включает
;страницу ROM-диска (там RAMFOS), HL=0 - вход в неё. Хвост трамплина (возврат
;основной страницы и RET) не используется - возврата в драйвер нет.
              MVI   A,80h    ;номер страницы ROM-диска
              LHLD  tplRamfos
              SHLD  tramp
              LHLD  tplRamfos+2h
              SHLD  tramp+2h
              LXI   H,0h     ;нулевой адрес чужой страницы = вход RAMFOS
              JMP   tramp

msgTitle:     DB    8Ah,90h,' ',8Ah,0h
msgIt64:      DB    ' F1 ',0Eh,' 64 ',0h
msgIt80:      DB    ' F2 ',0Eh,' 80 ',0h
msgItKey:     DB    ' F3 ',0Eh,' key ',0h
msgFooter:    DB    8Ah,' Tab ',0Eh,' block   Esc ',0Eh,' Quit(CP/M)',8Ah,0h
msgBlock:     DB    8Ah,90h,'  Перенос блока между страницами:  '
              DB    '<',1Dh,'>',8Ah,' 0 ',1Dh,' 1 ',8Ah,'     '
			  DB    '<',0Eh,'>',8Ah,' 0 ',0Eh,' 1 ',0h
msgSep:       DB    8Ah,20h,8Ah,0h

; --- Переключение 64/80 ---
;Переключение в режим 64: вывод и псевдокурсор возвращаются на ROM.
use64:        XRA   A
              STA   is80
              STA   caretOn
              LXI   H,outVt52
              SHLD  outDisp+1h
              SHLD  outSaved+1h
              SHLD  outJump+1h
              LXI   H,caret64
              SHLD  curCall+1h
              SHLD  curCond+1h
              JMP   menuQuit

;Переключение в режим 80: знак и псевдокурсор берются из своего движка.
use80:        MVI   A,0FFh
              STA   is80
              CMA
              STA   caretOn
;Установка векторов движка 80: put80 в outDisp, outSaved и outJump, cur80 в curCall
;и curCond; геометрия экрана - в scrPage, rowFirst и rowCount.
setVec80:     LXI   H,geoScreen
              SHLD  scrPage
              MOV   A,H
              ADD   L
              STA   endPage
              LXI   H,put80
              SHLD  outDisp+1h
              SHLD  outSaved+1h
              SHLD  outJump+1h
              LXI   H,geoRows
              SHLD  rowFirst
              LXI   H,0h
              SHLD  savedBg
              SHLD  bgColor
              LXI   H,cur80
              SHLD  curCall+1h
              SHLD  curCond+1h
              JMP   menuQuit

;Режим 80 колонок: 0 - режим 64 (вывод через ROM), иначе - свой движок.
is80:         DB    0h

; --- Начало драйвера 80 ---
; Экран 80: 9400h..BBFFh - 40 страниц, страница = пара соседних колонок;
; адрес клетки (cellAddr, rowOffset): (scrPage + колонка/2)*100h +
; 10*номер_строки + ряд знака; четная колонка - старший полубайт, нечетная -
; младший (маска в C, сдвиг - соседний знак бережётся ею); клетка 4 пикселя.
; Знакогенератор: таблицы по 8 байт на знак, индекс = код - 20h: fontKoi8 /
; fontLat7 / fontRus7, активная база - в fontPtr.
; Состояние: col80/row80 - печать (НЕ курсор RAMFOS), curOn80, escBuf, is80;
; курсор RAMFOS движок не двигает.
; Вход - put80 (A = код, адрес в outDisp/outSaved/outJump), выход - exit80:
; возвращает DE и вершину стека вызывающего (ПП 0D400h).
; disp80: 14h/16h - свои ветки, 20h..7Eh - печать, 7Fh - забой, от 80h -
; ctlCodes; младше 20h - сдвиг позиции без отрисовки, разбирает moveByCode
; по RAMFOS (docs/spmx/Ramfos.txt, п. 3.3).
;
;Выбор знака для КОИ-7: код от 0C0h - таблица русских знаков,
;иначе латиница; адрес таблицы уходит в fontPtr.
fontSel7:     MOV   A,C
              CPI   0C0h
              JNC   rusFont
              LXI   H,fontLat7
fontSave:     SHLD  fontPtr
              JMP   cmdPath

rusFont:      LXI   H,fontRus7
              JMP   fontSave

;Точка входа вывода кода в режиме 80: A = код, DE - вершина стека
;вызывающего (держится до exit80). Сначала служебный ввод (escRecv, 1Fh),
;затем выбор базы знакогенератора и разбор кода.
put80:        PUSH  D
              MOV   C,A
              CPI   1Bh
              JZ    escBegin
              LDA   escBuf
              ORA   A
              JNZ   escSeq
              MOV   A,C
              CPI   1Fh
              JZ    vtCls
;Знак берется из fontKoi8, если включен КОИ-8 (признак koiFlag);
;иначе выбор по коду в fontSel7.
put80Koi:     LDA   koiFlag
              ANA   A
              JZ    fontSel7
              LXI   H,fontKoi8
              SHLD  fontPtr
;Служебные коды: 1Bh - в прием escBegin, остальные - в disp80; адрес выхода
;(exit80) кладется на стек здесь - на него возвращаются узлы.
cmdPath:      LXI   H,exit80
              PUSH  H
              MOV   A,C
              LXI   H,tailLatch
              CPI   1Bh
              MVI   A,0F0h
              JNZ   disp80
              MOV   M,A
              RET

escBuf:       DB    0h,0h,0h,0h

;Начало приема последовательности escRecv: первый байт в escBuf.
escBegin:     LXI   H,escBuf
escByte:      MOV   M,A
              JMP   exit80

;Продолжение приема escRecv: второй байт разбирается здесь; пара 1Bh, 59h
;уходит в позиционирование (escLocate), ходовые коды - в vtUp..vtCls,
;неизвестная последовательность пересылается в ROM-тракт как текст.
escSeq:       LXI   H,escBuf+1h
              MOV   A,M
              ORA   A
              JNZ   escPair
              MOV   A,C
              CPI   59h     ;curs
              JZ    escByte
              CPI   41h     ;up
              JZ    vtUp
              CPI   42h
              JZ    vtDown  ;vtDn64
              CPI   43h
              JZ    vtRight ;vtRt64
              CPI   44h
              JZ    vtLeft  ;vtLf64
              CPI   45h
              JZ    vtCls   ;vtCls64
              CPI   48h
              JZ    vtHome  ;vtHome64
              CPI   4Ah
              JZ    clsBelowEsc     ;clsBelow64
              CPI   4Bh
              JZ    clsRightEsc     ;clsRight64
              CPI   46h
              JZ    escByte ;escParam2
              CPI   4Dh
              JZ    escByte ;escParam1
              CPI   53h
              JZ    vtScrollDown
              CPI   54h
              JZ    vtScrollUp
              PUSH  B
              MVI   C,1Bh
              CALL  ctlOut
              POP   B
              JMP   vtSend

;escRecv S: сдвиг кадра вниз от строки курсора - своя замена 91h: строки
;курсора..23 переписываются строкой ниже, строка курсора заливается фоном.
;Полоса - сплошной блок внутри каждой страницы (страница = пара колонок,
;строка = 10 байт), вниз копируется убыванием адресов: приёмник выше.
vtScrollDown: LHLD  col80        ;H - строка курсора
              MOV   A,H
              CPI   24d
              JNC   escDone ;на нижней строке сдвигать некуда
              MOV   C,H
              ADD   A
              ADD   A
              ADD   A
              ADD   C
              ADD   C ;A = 10*строка курсора
              MOV   C,A ;C - смещение строки курсора
              LDA   scrPage
              MOV   H,A ;H - страница (94h..BBh)
sdPage:       MOV   D,H ;DE - приёмник, HL - источник: за концом полосы
              MVI   E,0FAh ;250
              MVI   L,0F0h ;240
              MVI   A,240d
              SUB   C
              MOV   B,A ;B - длина полосы переноса
sdMove:       DCX   H
              DCX   D ;шаг до переноса - последний адрес не покидает страницу
              MOV   A,M
              XCHG
              MOV   M,A
              XCHG
              DCR   B
              JNZ   sdMove
              LDA   bgColor ;опустевшая строка - фоном
              MOV   L,C
              MVI   B,0Ah
sdFill:       MOV   M,A
              INR   L
              DCR   B
              JNZ   sdFill
              INR   H ;следующая пара колонок
              LDA   endPage
              CMP   H
              JNZ   sdPage
              JMP   escDone

;escRecv T: сдвиг кадра вверх до строки курсора - своя замена 9Ah: строки
;курсора+1..24 переписываются строкой выше, строка 24 заливается фоном.
;Полоса копируется возрастанием адресов: приёмник ниже источника.
vtScrollUp:   LHLD  col80
              MOV   A,H
              ORA   A
              JZ    escDone ;нулевой строкой вверх не идти
              CPI   24d
              JZ    escDone ;под нижней строкой содержимого нет
              MOV   C,H
              ADD   A
              ADD   A
              ADD   A
              ADD   C
              ADD   C
              MOV   C,A
              LDA   scrPage
              MOV   H,A
suPage:       MOV   D,H ;DE - приёмник: строка курсора
              MOV   E,C
              MOV   L,C
              MOV   A,C
              ADI   0Ah ;источник - следующая строка
              MOV   L,A
              MVI   A,240d
              SUB   C
              MOV   B,A
suMove:       MOV   A,M
              STAX  D
              INX   H
              INX   D
              DCR   B
              JNZ   suMove
              LDA   bgColor
              MVI   L,0F0h ;240 - строка 24
              MVI   B,0Ah
suFill:       MOV   M,A
              INR   L
              DCR   B
              JNZ   suFill
              INR   H
              LDA   endPage
              CMP   H
              JNZ   suPage
              JMP   escDone

vtUp:         MVI   C,19h
;Отдать служебный код ROM-путем (ctlOut) и обновить позицию.
vtSend:       CALL  ctlOut
              JMP   escDone

vtDown:       MVI   C,1Ah
              JMP   vtSend

;escRecv C: отдает 18h - ход вправо по RAMFOS (п. 3.3).
vtRight:      MVI   C,18h
              JMP   vtSend

;escRecv D: отдает 08h (ход влево по RAMFOS); код младше 20h, проходит как
;сдвиг позиции без отрисовки (ход подтвержден прогоном H80).
vtLeft:       MVI   C,8h
              JMP   vtSend

;escRecv E: очистка кадра движка цветом фона, позиция - в начало. Своя
;заливка вместо кода 1Fh: движок рисует свой кадр, и стирание по раскладке
;RAMFOS его не затирает. Сюда же приходит сырой код 1Fh из disp80.
vtCls:        LXI   D,geoScreen
              DCR   E ;страница перед первой парой колонок
              MOV   H,E
              MOV   B,D ;28h страниц
              XRA   A ;от нулевого смещения - весь кадр
              CALL  fillBelow
;escRecv H: позиция в начало экрана.
vtHome:       LXI   H,0h
              JMP   setPos

;escRecv J: стереть ниже курсора - тот же fillBelow, что в ветке clsBelow64, но по геометрии
;80: от строки row80+1, страниц 28h, заполнение цветом фона (bgColor).
clsBelowEsc:  LHLD  col80
              INR   H
              LXI   D,geoScreen
              DCR   E
              MOV   A,H
              MOV   H,E
              MOV   B,D
              CALL  fillBelow
              JMP   escDone

;escRecv K: стереть остаток строки - клетки от курсора до конца экрана;
;позицию печати ветка не меняет. Своя пара колонок чистится маской
;(соседний знак пары бережётся), последующие пары заливаются целыми
;байтами цвета фона, по странице на пару до конца экрана.
clsRightEsc:  LHLD  col80        ;H - строка, L - колонка
              MOV   A,H
              ADD   A
              ADD   A
              ADD   H
              ADD   A
              MOV   E,A ;E - смещение строки в странице
              MOV   A,L
              RAR ;CY - нечётная колонка, A - номер пары
              MVI   C,0F0h
              JC    crMasked
              MVI   C,0h ;чётная колонка - сосед справа тоже в диапазоне
crMasked:     MOV   L,A ;L - номер своей пары
              LDA   setVec80+1h
              ADD   L
              MOV   H,A ;H - страница своей пары
              MOV   L,E
              MVI   B,0Ah
;Десять байт пиксельных строк одной клетки - маской.
crOwn:        MOV   A,M
              ANA   C
              MOV   M,A
              INR   L
              DCR   B
              JNZ   crOwn
              LDA   bgColor ;остальные пары - целым байтом фона
              MOV   C,A
crNext:       INR   H ;следующая пара колонок
              LDA   endPage
              CMP   H
              JZ    escDone
              MOV   L,E
              MVI   B,0Ah
crFill:       MOV   M,C
              INR   L
              DCR   B
              JNZ   crFill
              JMP   crNext

;Старшая часть адреса конца экрана 80: к scrPage прибавлен младший байт
;geoScreen, то есть BCh. По нему циклы стирания находят последнюю страницу.
endPage:      DB    0h

;Служебный вывод кода из C тем же трактом put80, но с сохранением DE;
;пользуются ветки VT52 (vtSend) и забой (dl8).
ctlOut:       PUSH  D
              JMP   put80Koi

;Продолжение собранной последовательности escRecv: досылает в escBuf байты
;координат; код 4Dh выходит без изменений.
escPair:      CPI   4Dh
              JZ    escDone
              INX   H
              MOV   A,M
              ORA   A
              JNZ   escLocate
              MOV   M,C
              JMP   exit80

;Позиционирование 1Bh, 59h, (20h + строка), (20h + позиция): оба
;байта уходят в col80 и row80. Прогоном H80 подтверждено: печать
;ложится ровно в запрошенную клетку. Координаты зажимаются: строка-
;байт в 20h..38h, колонка-байт в 20h..6Fh - меньший байт дал бы
;отрицательную координату и портил расчёт адреса клетки.
escLocate:    DCX   H
              MOV   A,M
              CPI   46h
              JZ    escDone
              INX   H
              MOV   B,M
              MOV   A,B
              CPI   39h ;строк 25 - байт не выше 38h
              JC    lcRowLo
              MVI   B,38h
lcRowLo:      CPI   20h
              JNC   lcColHi
              MVI   B,20h
lcColHi:      MOV   A,C
              CPI   70h ;колонок 80 - байт не выше 6Fh
              JC    lcColLo
              MVI   C,6Fh
lcColLo:      CPI   20h
              JNC   lcDone
              MVI   C,20h
lcDone:       MOV   A,B
              SUI   20h
              MOV   H,A
              MOV   A,C
              SUI   20h
              MOV   L,A
;Поставить позицию из HL в col80 и row80 и выйти, очистив прием escRecv.
setPos:       SHLD  col80
;Очистить прием escRecv и выйти из узла.
escDone:      CALL  escClear
              JMP   exit80

;Сброс буфера приема escRecv (escBuf).
escClear:     LXI   H,0h
              SHLD  escBuf
              SHLD  escBuf+2h
              RET

;Диспетчер движка 80. Коды 14h, 16h и 18h разбираются здесь;
;20h..7Eh - печать, 7Fh - набор 08h, 20h, 08h (хода влево он не дает,
;см. dl8), от 80h - ctlCodes, коды младше 20h доходят до drawGlyph и
;там только сдвигают позицию (movePos).
disp80:       MOV   A,M
              ORA   A
              JNZ   tailBusy
              MOV   A,C
              CPI   14h
              JZ    clsScrTail
              CPI   16h
              JZ    clsLineTail
              CPI   7Fh
              JC    drawGlyph
              SUI   7Fh
              JNZ   ctlCodes
              MVI   A,8h
              CALL  put80
              MVI   A,20h
              CALL  put80
              MVI   A,8h
              CALL  put80
              RET

;Коды от 80h: 82h и 83h включают и выключают псевдокурсор (curOn80);
;младшие ветки пишут признак в ctlLatch - он нигде не читается.
ctlCodes:     SUI   3h
              RC
              SUI   2h
              JNC   ctlHi
              LXI   H,curOn80
              INR   A
              MOV   M,A
              RET

;Коды от 84h.
ctlHi:        SUI   02h
              JNC   ctlColor
;Защёлка ctlLatch: 0 для кода 84h, 0FFh для 85h; читателя в теле нет.
latchCtl:     LXI   H,ctlLatch
              INR   A
              CMA
              MOV   M,A
              RET

;86h - ничего, 87h - в защёлку, от A0h (коды цвета RAMFOS) - клетка со знака 0.
ctlColor:     RZ
              SUI   2h
              JC    latchCtl
              SUI   18h
              RC
              ADI   20h
;Отрисовка знака: глиф = fontPtr + 8*(код - 20h), клетка - cellAddr,
;далее цикл drawRows. Коды младше 20h уходят в movePos - ход без
;отрисовки.
drawGlyph:    MVI   H,20h
              SUB   H
              JC    movePos
              MOV   L,A
              DAD   H
              DAD   H
              DAD   H
              XCHG
              LHLD  fontPtr
              DAD   D
              XCHG
              CALL  cellAddr
              XCHG
              MVI   A,9h
drawRows:     PUSH  PSW
              PUSH  H
              MOV   A,M
              MOV   H,B
              DCR   H
              JZ    drawLowNib
              RLC
              RLC
              RLC
              RLC
drawLowNib:   MOV   H,A
              XCHG
              MOV   A,C
              ANA   M
              ORA   D
              MOV   M,A
              INR   L
              XCHG
              POP   H
              INX   H
              POP   PSW
              DCR   A
              JNZ   drawRows
              MVI   A,0F5h
;Следующая позиция после вывода знака; сюда же приходят служебные коды
;(младше 20h): A = код - 20h, разбирает их moveByCode. Выход за нижнюю
;строку окна - в scrollUpWin.
movePos:      LHLD  col80
              CALL  moveByCode
              XCHG
              MOV   C,E
              MOV   A,E
              MVI   E,0h
              ORA   A
              JM    scrollUpWin
              RAR
              LXI   H,pageSpan
              INR   D
              CMP   M
              JNC   scrollUpWin
              MOV   E,C
              DCR   D
;Выход за нижнюю границу окна: сдвиг экрана вверх на строку через стек - SPHL
;ставит вершину на следующую строку, POP читают её, MOV M пишут на место прежней.
scrollUpWin:  MOV   A,D
              INR   D
              ORA   A
              JM    savePos
              DCR   D
              LXI   H,rowCount
              CMP   M
              JC    savePos
              PUSH  D
              LXI   H,0h
              DAD   SP
              SHLD  savedSp
              LDA   rowFirst
              CALL  scrLine
;Перекладка экранной строки во всех страницах.
copyRowPg:    MOV   A,C
              ADI   0Ah
              MOV   L,A
              SPHL
              MOV   L,C
              MVI   A,0F0h
;Восемь байт за итерацию: POP читает, MOV M пишет.
copy8pop:     POP   D
              MOV   M,E
              INR   L
              MOV   M,D
              INR   L
              POP   D
              MOV   M,E
              INR   L
              MOV   M,D
              INR   L
              CMP   L
              JNC   copy8pop
              XRA   A
;Добить остаток страницы нулями.
zeroRest:     MOV   M,A
              INR   L
              JNZ   zeroRest
              INR   H
              DCR   B
              JNZ   copyRowPg
              LHLD  savedSp
              SPHL
              POP   D
              LDA   rowCount
              DCR   A
              MOV   D,A
;Записать позицию печати из DE в col80 и row80; возврат - через exit80.
savePos:      XCHG
              SHLD  col80
              RET

;Код 14h - свой, в RAMFOS такого нет: стирать от курсора до конца экрана
;(конец строки через colHome -> clsLineTail, затем строки ниже).
clsScrTail:   LHLD  col80
              PUSH  H
              CALL  clsLineTail
              POP   H
              PUSH  H
              LDA   rowCount
              SUB   H
;Следующая строка: row80++, колонка в ноль.
clsRowStep:   DCR   A
              JZ    clsRestore
              PUSH  PSW
              LXI   H,row80
              INR   M
              CALL  colHome
              POP   PSW
              JMP   clsRowStep

;Вернуть позицию, с которой началось стирание.
clsRestore:   POP   H
              SHLD  col80
              RET

;Обнулить колонку печати и стереть остаток строки - продолжение ниже.
;Вызывается зачисткой экрана (clsScrTail), кодом 18h больше не является.
colHome:      XRA   A
              STA   col80
;Код 16h и продолжение colHome: стирать от клетки курсора до конца строки.
;Нечётная колонка выравнивается пробелом, дальше байты обнуляются по страницам
;(страница = пара колонок), по 9 байт на знак.
clsLineTail:  LHLD  col80
              MOV   A,L
              PUSH  H
              RAR
              MVI   C,20h
              CC    put80
              CALL  cellAddr
              XTHL
              LDA   row80
              CMP   H
              POP   D
              SHLD  col80
              RNZ
              LHLD  scrPage
              MOV   A,D
              SUB   L
              MOV   B,A
              MOV   A,H
              SUB   B
              MOV   B,A
              XRA   A
;Страницы от клетки до конца экрана.
pgFillLp:     PUSH  D
              MVI   C,9h
;Девять байт знака.
byteFill:     STAX  D
              INR   E
              DCR   C
              JNZ   byteFill
              POP   D
              INR   D
              DCR   B
              JNZ   pgFillLp
              RET

;Выход из узла 80: возвращает DE и вершину стека вызывающего;
;адрес на стек кладет cmdPath.
exit80:       POP   D
              RET

;Псевдокурсор режима 80: XOR по девяти байтам клетки, состояние -
;в curOn80.
cur80:        LDA   curOn80 ; -- курсор для 80.
              ORA   A
              RZ
              CALL  cellAddr
              MVI   B,9h
              MOV   A,C
              CMA
              MOV   C,A
caretXorLp:   MOV   A,C
              XRA   M
              MOV   M,A
              INR   L
              DCR   B
              JNZ   caretXorLp
              LDA   caretOn
              CMA
              STA   caretOn
              RET

;Адрес пиксельной строки экрана 80 (9400h + 10*строка), число
;страниц - в B; пользуются перекладкой экрана при прокрутке.
scrLine:      CALL  rowOffset
              MOV   C,A
              LHLD  scrPage
              MOV   B,H
              MOV   H,L
              RET

;Ход позиции по служебному коду (номера - docs/spmx/Ramfos.txt, п. 3.3);
;A приходит как код - 20h, после знака - 0F5h; HL: H - строка, L - колонка.
;Границы строки бережет movePos: сверху позиция нулевая, снизу экран
;прокручивается. Вертикальные ходы колонку не меняют.
moveByCode:   CPI   0F5h
              JNZ   mbCode
              INR   L              ;знак выведен, следующая клетка правее
              RET
mbCode:       ADI   20h            ;из "код - 20h" снова в код
              CPI   8h
              JZ    mbLeft
              CPI   0Ah
              JZ    mbDown
              CPI   0Dh
              JZ    mbHomeCol
              CPI   0Ch
              JZ    mbHome
              CPI   7h
              JZ    mbBell
              CPI   18h
              JZ    mbRight
              CPI   19h
              JZ    mbUp
              CPI   1Ah
              JZ    mbDown
              RET                  ;прочие коды позицию не меняют
mbLeft:       DCR   L
              RET
mbRight:      INR   L
              RET
mbUp:         MOV   A,H
              ORA   A
              RZ                   ;от нулевой строки хода нет
              DCR   H
              RET
mbDown:       INR   H
              RET
mbHomeCol:    MVI   L,0h
              RET
mbHome:       MVI   C,1Fh          ;код 0Ch: очистить экран и позиция 0/0
              CALL  C09
              LXI   H,0h
              RET
mbBell:       CALL  sendBell
              RET

;Отдать в ROM код 07h - стандартный звук.
sendBell:     PUSH  B
              MVI   C,7h
              CALL  C09
              POP   B
              RET

;Адрес клетки текущей позиции: старшая часть - страница пары колонок
;(scrPage + col80/2), младшая - rowBase; младший бит колонки задает
;маску и сдвиг полубайта (на выходе B и C).
cellAddr:     LDA   scrPage
              MOV   H,A
              LDA   col80
              ORA   A
              RAR
              PUSH  PSW
              ADD   H
              MOV   H,A
              POP   PSW
              MVI   C,0F0h
              MVI   B,1h
              JC    rowBase
              MVI   C,0Fh
              DCR   B
;Номер строки с учетом первой (rowFirst).
rowBase:      LDA   rowFirst
              MOV   L,A
              LDA   row80
              ADD   L
;Смещение строки знака внутри страницы: 10 байт на строку.
rowOffset:    MOV   L,A
              ADD   A
              ADD   A
              ADD   L
              ADD   A
              MOV   L,A
              RET

;Хвост нераспознанной escRecv-последовательности: пока tailLatch ненулевой, байты
;не печатаются, а уходят в row80/col80 - так движок догоняет ROM, которому
;последовательность ушла как текст.
tailBusy:     ANI   3h
              JZ    tailCaret
              MVI   M,0h
              MOV   A,C
              ANI   0F0h
              RRC
              RRC
              RRC
              RRC
              SUI   4h
              RC
              SUI   2h
              RNC
              JMP   latchCtl

;Код 5Eh только увеличивает latch (0F1h), позицию не меняет.
tailCaret:    MOV   A,C
              CPI   5Eh
              JNZ   tailPos
              INR   M
              RET

;Первый байт хвоста идёт в row80 и взводит latch, второй - в col80.
tailPos:      ORA   A
              MOV   A,M
              MVI   M,0h
              RP
              LXI   D,col80
              SUI   0F8h
              JZ    tailStore
              LXI   D,row80
              MVI   A,0F8h
;Записать байт хвоста в col80 или row80 - выбор по значению latch.
tailStore:    MOV   M,A
              MOV   A,C
              ANI   7Fh
              STAX  D
              RET

;Шаблоны трамплина: в окно обмена ложатся словами (парами LHLD/SHLD) - так
;же boot2.1 переносит свой next. Пары режут команды пополам, но код
;настоящий: режим пересылки выбирается шаблоном, а не правкой байта в окне.
tplRead:      STA   pageRam  ;включить страницу из A (её задаёт вызывающий)
              MOV   C,M      ;прочитать байт чужой страницы по HL
              STA   pageMain ;вернуть основную страницу
              RET

tplWrite:     STA   pageRam
              MOV   M,C      ;записать байт в чужую страницу по HL
              STA   pageMain
              RET

tplRamfos:    STA   pageRom  ;включить страницу ROM-диска - там RAMFOS
              PCHL           ;HL=0 - нулевой адрес включённой страницы

;Защёлка хвоста escRecv: 0F0h - ждём строку, 0F8h - ждём позицию.
tailLatch:    DB    00h
;Признак кодов 84h/85h/87h; в теле драйвера не читается.
ctlLatch:     DB    00h
savedSp:      DB    00h,00h
col80:        DB    00h ;-курсор 80: Позиция.
row80:        DB    00h ;-           Строка.
;Признак псевдокурсора режима 80: 0 - не нарисован, 0FFh - нарисован.
curOn80:      DB    0FFh ; 0-без курсора, 0FFh-с курсором.

;Знакогенератор КОИ-8: 8 байт на знак, индекс = код - 20h.
fontKoi8:     DB    00h,00h,00h,00h,00h,00h,00h,00h
              DB    00h,02h,02h,02h,02h,02h,00h,02h
			  DB    00h,05h,05h,00h,00h,00h,00h,00h
              DB    00h,00h,05h,07h,05h,07h,05h,00h
              DB    00h,02h,07h,04h,07h,01h,07h,02h
			  DB    00h,04h,04h,01h,02h,04h,01h,01h
			  DB    00h,02h,05h,02h,05h,05h,05h,03h
			  DB    00h,02h,02h,04h,00h,00h,00h,00h
              DB    00h,02h,04h,04h,04h,04h,04h,02h
			  DB    00h,02h,01h,01h,01h,01h,01h,02h
			  DB    00h,00h,00h,05h,02h,05h,00h,00h
              DB    00h,00h,02h,02h,07h,02h,02h,00h
              DB    00h,00h,00h,00h,00h,02h,02h,04h
			  DB    00h,00h,00h,00h,07h,00h,00h,00h
              DB    00h,00h,00h,00h,00h,00h,02h,02h
			  DB    00h,00h,01h,01h,02h,02h,04h,04h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,02h,06h,02h,02h,02h,02h,02h
			  DB    00h,02h,05h,01h,01h,02h,04h,07h
			  DB    00h,02h,05h,01h,02h,01h,05h,02h
			  DB    00h,01h,02h,04h,05h,07h,01h,01h
			  DB    00h,07h,04h,06h,01h,01h,05h,02h
			  DB    00h,02h,05h,04h,06h,05h,05h,02h
			  DB    00h,07h,01h,01h,02h,02h,02h,02h
			  DB    00h,02h,05h,05h,02h,05h,05h,02h
			  DB    00h,02h,05h,05h,03h,01h,05h,02h
			  DB    00h,00h,00h,02h,00h,00h,02h,00h
              DB    00h,00h,00h,02h,00h,00h,02h,04h
			  DB    00h,00h,01h,02h,04h,02h,01h,00h
              DB    00h,00h,00h,07h,00h,07h,00h,00h
              DB    00h,00h,04h,02h,01h,02h,04h,00h
              DB    00h,02h,05h,01h,02h,02h,00h,02h
			  DB    00h,02h,07h,07h,07h,07h,04h,03h
			  DB    00h,02h,05h,05h,05h,07h,05h,05h
			  DB    00h,06h,05h,05h,06h,05h,05h,06h
			  DB    00h,02h,05h,04h,04h,04h,05h,02h
			  DB    00h,06h,05h,05h,05h,05h,05h,06h
			  DB    00h,07h,04h,04h,06h,04h,04h,07h
			  DB    00h,07h,04h,04h,06h,04h,04h,04h
			  DB    00h,02h,04h,04h,05h,05h,05h,02h
			  DB    00h,05h,05h,05h,07h,05h,05h,05h
			  DB    00h,07h,02h,02h,02h,02h,02h,07h
			  DB    00h,01h,01h,01h,01h,05h,05h,02h
			  DB    00h,05h,05h,05h,06h,05h,05h,05h
			  DB    00h,04h,04h,04h,04h,04h,04h,07h
			  DB    00h,05h,07h,05h,05h,05h,05h,05h
			  DB    00h,06h,05h,05h,05h,05h,05h,05h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,06h,05h,05h,05h,06h,04h,04h
			  DB    00h,02h,05h,05h,05h,05h,05h,03h
			  DB    00h,06h,05h,05h,06h,05h,05h,05h
			  DB    00h,02h,05h,04h,02h,01h,05h,02h
			  DB    00h,07h,02h,02h,02h,02h,02h,02h
			  DB    00h,05h,05h,05h,05h,05h,05h,03h
			  DB    00h,05h,05h,05h,05h,05h,05h,02h
			  DB    00h,05h,05h,07h,07h,07h,07h,02h
			  DB    00h,05h,05h,05h,02h,05h,05h,05h
			  DB    00h,05h,05h,05h,05h,02h,02h,02h
			  DB    00h,07h,01h,01h,02h,04h,04h,07h
			  DB    00h,06h,04h,04h,04h,04h,04h,06h
			  DB    00h,00h,04h,04h,02h,02h,01h,01h
			  DB    00h,03h,01h,01h,01h,01h,01h,03h
			  DB    00h,02h,05h,00h,00h,00h,00h,00h
              DB    00h,00h,00h,00h,00h,00h,00h,07h
			  DB    00h,0Ah,0Dh,0Dh,0Dh,0Dh,0Dh,0Ah
			  DB    00h,02h,05h,05h,05h,07h,05h,05h
			  DB    00h,07h,04h,06h,05h,05h,05h,06h
			  DB    00h,05h,05h,05h,05h,05h,05h,07h
			  DB    00h,02h,05h,05h,05h,05h,05h,0Fh
			  DB    00h,07h,04h,04h,06h,04h,04h,07h
			  DB    00h,02h,07h,07h,07h,07h,02h,02h
			  DB    00h,07h,05h,04h,04h,04h,04h,04h
			  DB    00h,05h,05h,05h,02h,05h,05h,05h
			  DB    00h,05h,05h,05h,05h,05h,05h,03h
			  DB    00h,07h,00h,05h,05h,05h,05h,03h
			  DB    00h,05h,05h,05h,06h,05h,05h,05h
			  DB    00h,02h,05h,05h,05h,05h,05h,05h
			  DB    00h,05h,07h,05h,05h,05h,05h,05h
			  DB    00h,05h,05h,05h,07h,05h,05h,05h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,07h,05h,05h,05h,05h,05h,05h
			  DB    00h,03h,05h,05h,03h,05h,05h,05h
			  DB    00h,06h,05h,05h,05h,06h,04h,04h
			  DB    00h,02h,05h,04h,04h,04h,05h,02h
			  DB    00h,07h,02h,02h,02h,02h,02h,02h
			  DB    00h,05h,05h,05h,03h,01h,05h,02h
			  DB    00h,05h,07h,07h,02h,07h,07h,05h
			  DB    00h,06h,05h,05h,06h,05h,05h,06h
			  DB    00h,04h,04h,06h,05h,05h,05h,06h
			  DB    00h,05h,05h,04h,06h,05h,05h,06h
			  DB    00h,02h,05h,01h,02h,01h,05h,02h
			  DB    00h,05h,05h,05h,07h,07h,07h,07h
			  DB    00h,02h,05h,01h,03h,01h,05h,02h
			  DB    00h,0Ah,0Ah,0Ah,0Eh,0Eh,0Eh,0Fh
			  DB    00h,05h,05h,05h,05h,03h,01h,01h
			  DB    00h,0Fh,0Fh,0Fh,0Fh,0Fh,0Fh,0Fh
			  DB    87h,4Fh

;Знакогенератор КОИ-7, латиница: 8 байт на знак, индекс = код - 20h.
fontLat7:     DB    00h,00h,00h,00h,00h,00h,00h,00h
              DB    00h,02h,02h,02h,02h,02h,00h,02h
			  DB    00h,05h,05h,00h,00h,00h,00h,00h
              DB    00h,00h,05h,07h,05h,07h,05h,00h
              DB    00h,02h,07h,04h,07h,01h,07h,02h
			  DB    00h,04h,04h,01h,02h,04h,01h,01h
			  DB    00h,02h,05h,02h,05h,05h,05h,03h
			  DB    00h,02h,02h,04h,00h,00h,00h,00h
              DB    00h,02h,04h,04h,04h,04h,04h,02h
			  DB    00h,02h,01h,01h,01h,01h,01h,02h
			  DB    00h,00h,00h,05h,02h,05h,00h,00h
              DB    00h,00h,02h,02h,07h,02h,02h,00h
              DB    00h,00h,00h,00h,00h,02h,02h,04h
			  DB    00h,00h,00h,00h,07h,00h,00h,00h
              DB    00h,00h,00h,00h,00h,00h,02h,02h
			  DB    00h,00h,01h,01h,02h,02h,04h,04h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,02h,06h,02h,02h,02h,02h,02h
			  DB    00h,02h,05h,01h,01h,02h,04h,07h
			  DB    00h,02h,05h,01h,02h,01h,05h,02h
			  DB    00h,01h,02h,04h,05h,07h,01h,01h
			  DB    00h,07h,04h,06h,01h,01h,05h,02h
			  DB    00h,02h,05h,04h,06h,05h,05h,02h
			  DB    00h,07h,01h,01h,02h,02h,02h,02h
			  DB    00h,02h,05h,05h,02h,05h,05h,02h
			  DB    00h,02h,05h,05h,03h,01h,05h,02h
			  DB    00h,00h,00h,02h,00h,00h,02h,00h
              DB    00h,00h,00h,02h,00h,00h,02h,04h
			  DB    00h,00h,01h,02h,04h,02h,01h,00h
              DB    00h,00h,00h,07h,00h,07h,00h,00h
              DB    00h,00h,04h,02h,01h,02h,04h,00h
              DB    00h,02h,05h,01h,02h,02h,00h,02h
			  DB    00h,02h,07h,07h,07h,07h,04h,03h
			  DB    00h,02h,05h,05h,05h,07h,05h,05h
			  DB    00h,06h,05h,05h,06h,05h,05h,06h
			  DB    00h,02h,05h,04h,04h,04h,05h,02h
			  DB    00h,06h,05h,05h,05h,05h,05h,06h
			  DB    00h,07h,04h,04h,06h,04h,04h,07h
			  DB    00h,07h,04h,04h,06h,04h,04h,04h
			  DB    00h,02h,04h,04h,05h,05h,05h,02h
			  DB    00h,05h,05h,05h,07h,05h,05h,05h
			  DB    00h,07h,02h,02h,02h,02h,02h,07h
			  DB    00h,01h,01h,01h,01h,05h,05h,02h
			  DB    00h,05h,05h,05h,06h,05h,05h,05h
			  DB    00h,04h,04h,04h,04h,04h,04h,07h
			  DB    00h,05h,07h,05h,05h,05h,05h,05h
			  DB    00h,06h,05h,05h,05h,05h,05h,05h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,06h,05h,05h,05h,06h,04h,04h
			  DB    00h,02h,05h,05h,05h,05h,05h,03h
			  DB    00h,06h,05h,05h,06h,05h,05h,05h
			  DB    00h,02h,05h,04h,02h,01h,05h,02h
			  DB    00h,07h,02h,02h,02h,02h,02h,02h
			  DB    00h,05h,05h,05h,05h,05h,05h,03h
			  DB    00h,05h,05h,05h,05h,05h,05h,02h
			  DB    00h,05h,05h,07h,07h,07h,07h,02h
			  DB    00h,05h,05h,05h,02h,05h,05h,05h
			  DB    00h,05h,05h,05h,05h,02h,02h,02h
			  DB    00h,07h,01h,01h,02h,04h,04h,07h
			  DB    00h,06h,04h,04h,04h,04h,04h,06h
			  DB    00h,00h,04h,04h,02h,02h,01h,01h
			  DB    00h,03h,01h,01h,01h,01h,01h,03h
			  DB    00h,02h,05h,00h,00h,00h,00h,00h
              DB    00h,00h,00h,00h,00h,00h,00h,07h
			  DB    00h,00h,03h,04h,06h,04h,04h,07h
			  DB    00h,00h,02h,05h,05h,05h,05h,03h
			  DB    00h,04h,04h,06h,05h,05h,05h,06h
			  DB    00h,00h,02h,05h,04h,04h,05h,02h
			  DB    00h,01h,01h,03h,05h,05h,05h,03h
			  DB    00h,00h,02h,05h,05h,06h,04h,03h
			  DB    00h,02h,05h,04h,06h,04h,04h,04h
			  DB    00h,00h,02h,05h,05h,03h,01h,06h
			  DB    00h,04h,04h,06h,05h,05h,05h,05h
			  DB    00h,02h,00h,02h,02h,02h,02h,02h
			  DB    00h,01h,00h,01h,01h,01h,05h,02h
			  DB    00h,04h,04h,05h,06h,05h,05h,05h
			  DB    00h,04h,04h,04h,04h,04h,04h,02h
			  DB    00h,00h,05h,07h,05h,05h,05h,05h
			  DB    00h,00h,06h,05h,05h,05h,05h,05h
			  DB    00h,00h,02h,05h,05h,05h,05h,02h
			  DB    00h,00h,06h,05h,05h,06h,04h,04h
			  DB    00h,00h,03h,05h,05h,03h,01h,01h
			  DB    00h,00h,03h,04h,04h,04h,04h,04h
			  DB    00h,00h,02h,05h,04h,01h,05h,02h
			  DB    00h,04h,04h,06h,04h,04h,04h,03h
			  DB    00h,00h,05h,05h,05h,05h,05h,03h
			  DB    00h,00h,05h,05h,05h,05h,05h,02h
			  DB    00h,00h,05h,05h,07h,07h,07h,02h
			  DB    00h,00h,05h,05h,02h,02h,05h,05h
			  DB    00h,00h,05h,05h,05h,07h,01h,06h
			  DB    00h,00h,07h,01h,01h,04h,04h,07h
			  DB    00h,01h,02h,02h,06h,02h,02h,01h
			  DB    00h,02h,02h,02h,02h,02h,02h,02h
			  DB    00h,04h,02h,02h,03h,02h,02h,04h
			  DB    00h,07h,00h,00h,00h,00h,00h,00h
              DB    00h,07h,07h,07h,07h,07h,07h,07h
			  DB    87h,4Fh

;Знакогенератор КОИ-7, русские знаки (коды от 0C0h).
fontRus7:     DB    00h,00h,00h,00h,00h,00h,00h,00h
              DB    00h,02h,02h,02h,02h,02h,00h,02h
			  DB    00h,05h,05h,00h,00h,00h,00h,00h
              DB    00h,00h,05h,07h,05h,07h,05h,00h
              DB    00h,02h,07h,04h,07h,01h,07h,02h
			  DB    00h,04h,04h,01h,02h,04h,01h,01h
			  DB    00h,02h,05h,02h,05h,05h,05h,03h
			  DB    00h,02h,02h,04h,00h,00h,00h,00h
              DB    00h,02h,04h,04h,04h,04h,04h,02h
			  DB    00h,02h,01h,01h,01h,01h,01h,02h
			  DB    00h,00h,00h,05h,02h,05h,00h,00h
              DB    00h,00h,02h,02h,07h,02h,02h,00h
              DB    00h,00h,00h,00h,00h,02h,02h,04h
			  DB    00h,00h,00h,00h,07h,00h,00h,00h
              DB    00h,00h,00h,00h,00h,00h,02h,02h
			  DB    00h,00h,01h,01h,02h,02h,04h,04h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,02h,06h,02h,02h,02h,02h,02h
			  DB    00h,02h,05h,01h,01h,02h,04h,07h
			  DB    00h,02h,05h,01h,02h,01h,05h,02h
			  DB    00h,01h,02h,04h,05h,07h,01h,01h
			  DB    00h,07h,04h,06h,01h,01h,05h,02h
			  DB    00h,02h,05h,04h,06h,05h,05h,02h
			  DB    00h,07h,01h,01h,02h,02h,02h,02h
			  DB    00h,02h,05h,05h,02h,05h,05h,02h
			  DB    00h,02h,05h,05h,03h,01h,05h,02h
			  DB    00h,00h,00h,02h,00h,00h,02h,00h
              DB    00h,00h,00h,02h,00h,00h,02h,04h
			  DB    00h,00h,01h,02h,04h,02h,01h,00h
              DB    00h,00h,00h,07h,00h,07h,00h,00h
              DB    00h,00h,04h,02h,01h,02h,04h,00h
              DB    00h,02h,05h,01h,02h,02h,00h,02h
			  DB    00h,00h,0Ah,0Dh,0Dh,0Dh,0Dh,0Ah
			  DB    00h,00h,02h,05h,05h,05h,05h,03h
			  DB    00h,03h,04h,02h,05h,05h,05h,02h
			  DB    00h,00h,05h,05h,05h,05h,05h,07h
			  DB    00h,00h,02h,05h,05h,05h,05h,0Fh
			  DB    00h,00h,02h,05h,05h,06h,04h,03h
			  DB    00h,00h,02h,07h,07h,07h,02h,02h
			  DB    00h,00h,07h,04h,04h,04h,04h,04h
			  DB    00h,00h,05h,05h,02h,02h,05h,05h
			  DB    00h,00h,05h,05h,05h,05h,05h,03h
			  DB    00h,00h,07h,00h,05h,05h,05h,03h
			  DB    00h,00h,05h,05h,06h,05h,05h,05h
			  DB    00h,00h,02h,05h,05h,05h,05h,05h
			  DB    00h,00h,05h,07h,05h,05h,05h,05h
			  DB    00h,00h,05h,05h,05h,07h,05h,05h
			  DB    00h,00h,02h,05h,05h,05h,05h,02h
			  DB    00h,00h,07h,05h,05h,05h,05h,05h
			  DB    00h,00h,03h,05h,05h,03h,05h,05h
			  DB    00h,00h,06h,05h,05h,06h,04h,04h
			  DB    00h,00h,02h,05h,04h,04h,05h,02h
			  DB    00h,00h,07h,02h,02h,02h,02h,02h
			  DB    00h,00h,05h,05h,05h,03h,01h,06h
			  DB    00h,00h,05h,07h,02h,07h,07h,05h
			  DB    00h,00h,06h,05h,06h,05h,05h,06h
			  DB    00h,00h,04h,04h,06h,05h,05h,06h
			  DB    00h,00h,05h,04h,06h,05h,05h,06h
			  DB    00h,00h,06h,01h,02h,01h,05h,02h
			  DB    00h,00h,05h,05h,07h,07h,07h,07h
			  DB    00h,00h,06h,01h,03h,01h,05h,02h
			  DB    00h,00h,0Ah,0Ah,0Eh,0Eh,0Eh,0Fh
			  DB    00h,00h,05h,05h,05h,03h,01h,01h
			  DB    00h,00h,0Ch,04h,06h,05h,05h,06h
			  DB    00h,0Ah,0Dh,0Dh,0Dh,0Dh,0Dh,0Ah
			  DB    00h,02h,05h,05h,05h,07h,05h,05h
			  DB    00h,07h,04h,06h,05h,05h,05h,06h
			  DB    00h,05h,05h,05h,05h,05h,05h,07h
			  DB    00h,02h,05h,05h,05h,05h,05h,0Fh
			  DB    00h,07h,04h,04h,06h,04h,04h,07h
			  DB    00h,02h,07h,07h,07h,07h,02h,02h
			  DB    00h,07h,05h,04h,04h,04h,04h,04h
			  DB    00h,05h,05h,05h,02h,05h,05h,05h
			  DB    00h,05h,05h,05h,05h,05h,05h,03h
			  DB    00h,07h,00h,05h,05h,05h,05h,03h
			  DB    00h,05h,05h,05h,06h,05h,05h,05h
			  DB    00h,02h,05h,05h,05h,05h,05h,05h
			  DB    00h,05h,07h,05h,05h,05h,05h,05h
			  DB    00h,05h,05h,05h,07h,05h,05h,05h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,07h,05h,05h,05h,05h,05h,05h
			  DB    00h,03h,05h,05h,03h,05h,05h,05h
			  DB    00h,06h,05h,05h,05h,06h,04h,04h
			  DB    00h,02h,05h,04h,04h,04h,05h,02h
			  DB    00h,07h,02h,02h,02h,02h,02h,02h
			  DB    00h,05h,05h,05h,03h,01h,05h,02h
			  DB    00h,05h,07h,07h,02h,07h,07h,05h
			  DB    00h,06h,05h,05h,06h,05h,05h,06h
			  DB    00h,04h,04h,06h,05h,05h,05h,06h
			  DB    00h,05h,05h,04h,06h,05h,05h,06h
			  DB    00h,02h,05h,01h,02h,01h,05h,02h
			  DB    00h,05h,05h,05h,07h,07h,07h,07h
			  DB    00h,02h,05h,01h,03h,01h,05h,02h
			  DB    00h,0Ah,0Ah,0Ah,0Eh,0Eh,0Eh,0Fh
			  DB    00h,05h,05h,05h,05h,03h,01h,01h
			  DB    00h,0Fh,0Fh,0Fh,0Fh,0Fh,0Fh,0Fh
			  DB    87h,4Fh

scrPage:      DB    0h
;Длина строки экрана 80 в байтах (28h); читается вместе со scrPage.
pageSpan:     DB    0h
fontPtr:      DB    0h,0h,0h
rowFirst:     DB    0h
rowCount:     DB    0h

;Число строк и номер первой строки (ст./мл. байты).
geoRows:      EQU   1900h
;Длина строки в байтах (28h, по байту на пару колонок) и первая страница
;экрана 9400h (ст./мл. байты).
geoScreen:    EQU   2894h

;Матрица знаков режима 80: 7x3, интервал 1 точка.

biosRet:      EQU   0FFC6h ;-Вектор возврата в Bios CP/M.
opSel:        EQU   0FFDEh ;-признак операции.
dataCell:     EQU   0FFDFh ;-входные/выходные данные.

;Порты переключения страниц памяти машины (в загрузчике DSP3BOOT.ASM те же
;порты названы pageReg и pageRes):
pageMain:     EQU   0FFFCh   ;вернуть основную страницу.
pageRam:      EQU   0FFFDh   ;открыть страницу RAM-диска, её номер - в A.
pageRom:      EQU   0FFFEh   ;открыть страницу ROM-диска - на ней RAMFOS.

tramp:        EQU   0FFD0h   ;-адрес трамплина в окне обмена страницами.

;Служебные ячейки RAMFOS (docs/spmx/Ramfos.txt, п. 3.2).
koiFlag:      EQU   0C62Ch ;признак КОИ: КОИ-8 - 00h, КОИ-7 - FFh.
rllatch:      EQU   0C62Dh ;признак РУС/LAT: РУС - FFh, LAT - 00h.
bgColor:      EQU   0C65Ch ;цвет (ч/б) фона экрана, пара байтов C65Ch/C65Dh.
menuCmd:      EQU   0C65Fh ;у RAMFOS - плотность записи на ленту/тип принтера.
;              Значение 31h вызывает меню драйвера, при выходе он пишет 30h.

;Ячейки BIOS RAMFOS, которых нет в списке документа: размечены в исходнике
;биоса (_my/SPMX_java/sources/RAMF_6.4/BIOS_6.4.ASM).
romFrameLim:  EQU   0D232h ;границы текстовой области биоса в байтах (шаг 10):
;              мл. - курсор без прокрутки (240), ст. - предел кадра (250).
;              То же слово ставит биос (K4A); в его исходнике - d33/d34.
keyLatch:     EQU   0D225h ;защёлка ответа ПП 0C812h: nonzero - матрицу не
;              перечитывать; снимает ввод символа (0C803h), здесь - askBlock.
;              В исходнике биоса - d2B.

;Кадр движка 80 на время вывода ROM переносится целиком: ROM пишет по экрану.
frameAdr:     EQU   90F0h  ;кадр в памяти экрана.
frameBuf:     EQU   8E00h  ;буфер, куда он кладётся перед выводом ROM.
frameLen:     EQU   0A30h  ;длина кадра.

;Порты клавиатурного ПП КР580ВВ55 (в Cursor.ASM те же имена):
kbda:         EQU   0FFE0h ;порт A - выбор строки клавиатурной матрицы.
kbdb:         EQU   0FFE1h ;порт B - чтение столбцов матрицы (B7..B2).
kbdc:         EQU   0FFE2h ;порт C - старший разряд правит индикатором РУС.
kbdr:         EQU   0FFE3h ;регистр режима ПП.

;Порты контроллера НГМД: нужны quitRamfos, чтобы не уйти в RAMFOS посреди
;обмена с диском.
fdcCmd:       EQU   0FFE8h ;ВГ93: запись - команда, чтение - статус (бит 0 - BUSY).
drvSel:       EQU   0FFF3h ;защёлка порта FFF3, бит 0 - выбор привода.

;Явный признак сборки: по нему загрузчик отличает её от прежних DSP3.xx без
;подписи (включая авторскую 3.14); со ступенью boot2.1 страница различается
;байтом 0D40Fh (CALL у драйвера, CNZ у ступени). Адрес - последние байты
;тела, от длины; длину и признак сверяет Dsp3SelfTest.
sigDsp:       DB    'DSP315'

; --- конец исходника ассемблера RAMFOS ---