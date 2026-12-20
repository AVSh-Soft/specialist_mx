;-----------------------------------------------------------------------------
; DSP3 v3.15 - загрузчик драйвера: первая часть сборки DSP315.COM, ORG 0100h.
; Оригинал - v3.14 (AVSh, 1996), данная сборка отличается (см. DSP3.ASM).
;
; Работает из-под CP/M, а CP/M занимает дополнительную страницу ОЗУ: верх
; основной страницы  RAM (0D3FDh и выше) загрузчику напрямую не виден. Доступ
; к чужой странице собирается трамплином в окне обмена страницами, с 0FFD0h, и
; вызывается как CALL 0FFD0h:
;   trRead - прочитать байт основной страницы: запись в 0FFFCh включает основную,
;            MOV C,M берёт байт по HL, запись в 0FFFDh возвращает дополнительную
;            (её номер задаёт значение в A);
;   trWrite- тот же трамплин, что и trRead, только пишет MOV M,C;
;   trBack - возврат в CP/M по 0FFD0h;
;   trBody - вход в тело драйвера по 0FFD7h.
; Окно обмена принадлежит не нам (с 0FFD0h - свой трамплин RAMFOS), поэтому его
; первые 16 байтов сохраняются в buf и возвращаются на место перед каждым выходом
; в CP/M - restWin.
; bodyLen обязана равняться фактическому размеру тела (DSP3.ASM): переносится
; ровно bodyLen байтов.
;
; Трансляция, проверка раскладки и побайтная сверка - Dsp3SelfTest.
;-----------------------------------------------------------------------------
            ORG   0100h

            LXI   H,exchWinAdr ;сохраняем чужой код из окна обмена в буфер
            LXI   D,buf
            MVI   B,bufLen
            CALL  cpBlock
            LXI   H,trRead     ;в окно обмена ставим ПП чтения байта
            LXI   D,exchWinAdr
            MVI   B,trReadLen
            CALL  cpBlock
            LXI   H,C12+2d     ;старые версии DSP подменяли вектор опроса клавиатуры
            XRA   A            ;в 0C812h, поэтому цель проверить старший байт вектора
            CALL  exchWinAdr
            MOV   A,C
            CPI   0D4h         ;если старший байт >= 0D4h, то работает старый DSP.COM
            JNC   oldDsp       ;выдаем сообщение и выходим
            LXI   H,sigOrg     ;проверяем явный признак текущего драйвера DSP -
            MVI   B,sigLen     ;подпись в конце тела установленного драйвера
            LXI   D,sigRef
sigLp:      XRA   A
            CALL  exchWinAdr
            LDAX  D
            CMP   C
            JNZ   notCurDsp
            INX   D
            INX   H
            DCR   B
            JNZ   sigLp
            JMP   curDsp       ;обнаружен текущий драйвер DSP - выдаем сообщение и выходим
notCurDsp:  LXI   H,dsp3xxCall ;иначе проверяем, что предыдущие версии DSP3.xx имели
            XRA   A            ;команду CALL по адресу dsp3xxCall (0D40Fh)
            CALL  exchWinAdr
            MOV   A,C
            CPI   0CDh         ;если обнаружили команду CALL, то работает DSP3.xx или ниже
            JZ    oldDsp       ;выдаем сообщение и выходим
            LXI   H,trWrite    ;иначе в окно обмена ставим ПП записи байта
            LXI   D,exchWinAdr
            MVI   B,trWriteLen
            CALL  cpBlock
            LXI   D,bodyBegin  ;тело DSP в файле идёт сразу за загрузчиком
            LXI   H,bodyOrg
            LXI   B,bodyLen
movDspLp:   LDAX  D
            PUSH  B
            MOV   C,A
            XRA   A
            CALL  exchWinAdr
            POP   B
            INX   D
            INX   H
            DCX   B
            MOV   A,B
            ORA   C
            JNZ   movDspLp
            LXI   H,trBack     ;далее в окно обмена ставим ПП для вызова инициализации DSP
            LXI   D,exchWinAdr
            MVI   B,trCallLen
            CALL  cpBlock
            LXI   H,0h         ;сохраняем вершину штатного стека
            DAD   SP
            SHLD  spBuf
            LXI   SP,0D2FFh    ;устанавливаем вершину стека и вызываем инициализацию DSP
            JMP   exchWinAdr+trBackLen

oldDsp:     CALL  restWin ;старый DSP уже установлен - выходим
            LXI   D,msgOld
            JMP   msgOut
curDsp:     CALL  restWin ;текущий DSP уже установлен - выходим
            LXI   D,msgSame
msgOut:     MVI   C,9h
            CALL  5h
            JMP   warmBoot

;Вернуть стек CP/M, затем её страницу и окно обмена
backCpm:    LHLD  spBuf
            SPHL
            CALL  restWin
            JMP   warmBoot

;Возвратить чужой код в окно обмена из буфера
restWin:    LXI   H,buf
            LXI   D,exchWinAdr
            MVI   B,bufLen
            CALL  cpBlock
            RET

;Перенос B байтов из (HL) в (DE)
cpBlock:    MOV   A,M
            STAX  D
            INX   H
            INX   D
            DCR   B
            JNZ   cpBlock
            RET

;ПП вызова инициализации программы DSP
trBack:     XRA   A       ;0FFD0h: возврат в CP/M - вернуть ей её страницу
            STA   pageRes
            JMP   backCpm
trBody:     STA   pageReg ;0FFD7h: вход в тело драйвера - основная страница, там 0D3FDh
            JMP   bodyOrg
trCallEnd:  EQU   $
trCallLen:  EQU   trCallEnd-trBack
trBackLen:  EQU   trBody-trBack

;Прочитать байт в C из основной страницы по адресу HL
trRead:     STA   pageReg
            MOV   C,M
            STA   pageRes
            RET
trReadEnd:  EQU   $
trReadLen:  EQU   trReadEnd-trRead

;Записать C в основную страницу памяти по адресу HL
trWrite:    STA   pageReg
            MOV   M,C
            STA   pageRes
            RET
trWriteEnd: EQU   $
trWriteLen: EQU   trWriteEnd-trWrite

msgOld:     DB    'Обнаружена предыдущая версия программы DSPxxx.COM!$'
msgSame:    DB    'Программа '
sigRef:     DB    'DSP315' ; явный признак установленного DSP3, читается по sigOrg
            DB    '.COM уже активна!$'
sigLen:     EQU   6d       ; Длина явного признака установленного драйвера.

buf:        DB    'AVShAVShAVShAVSh'
bufEnd:     EQU   $
bufLen:     EQU   bufEnd-buf ;16 байт

spBuf:      DW    0h

warmBoot:   EQU   0h     ;"Горячий" перезапуск CP/M после запуска DSP.
C12:        EQU   0C812h ;Опрос нажатия клавиатуры; A=00(FF) - нет (да), F=нуль (нет).
dsp3xxCall: EQU   0D40Fh ;Адрес CALL у программы DSP3xx (3.14 и ниже)

bodyOrg:    EQU   0D3FDh                 ;Размещение модуля DSP в основной странице RAM
bodyLen:    EQU   5175d                  ;Длина модуля DSP (её печатает Dsp3SelfTest).
sigOrg:     EQU   bodyOrg+bodyLen-sigLen ;Адрес признака в основной странице.

exchWinAdr: EQU   0FFD0h ;Начало размещения микропрограмм в окне обмена страниц памяти

;Порт выключения (закрытие) страниц RAM/ROM-дисков
pageReg:    EQU   0FFFCh
;Порт открытия страницы RAM-диска:
;бит D7=0, а битами D0...D2 задают номер страницы
pageRes:    EQU   0FFFDh

bodyBegin:  EQU   $ ;Модуль DSP размещен сразу после boot.

            END