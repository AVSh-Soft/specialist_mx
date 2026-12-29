package ru.avsh.specialist.mx.tools;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Тесты общего макро-диалекта ассемблеров {@link Asm8080} и {@link AsmZ80}:
 * определения/вызовы макросов, подстановка аргументов ({@code &имя} и голое имя),
 * {@code local}, блоки {@code if}/{@code rept}, директивы заголовка и диагностика.
 *
 * @author AVSh
 */
class AsmMacroTest {

    // ------------------------------------------------------------------ помощники

    private static List<String> errZ(final String source) {
        return AsmZ80.assemble(source, StandardCharsets.ISO_8859_1).getErrors();
    }

    private static List<String> errI(final String source) {
        return Asm8080.assemble(source, StandardCharsets.ISO_8859_1).getErrors();
    }

    private static void expectZ(final String hex, final String source) {
        final AsmResult res = AsmZ80.assemble(source, StandardCharsets.ISO_8859_1);
        assertTrue(res.isOk(), () -> res.getErrors().toString());
        assertArrayEquals(bytes(hex), res.getImage());
    }

    private static void expectI(final String hex, final String source) {
        final AsmResult res = Asm8080.assemble(source, StandardCharsets.ISO_8859_1);
        assertTrue(res.isOk(), () -> res.getErrors().toString());
        assertArrayEquals(bytes(hex), res.getImage());
    }

    private static byte[] bytes(final String hex) {
        final String[] items = hex.trim().isEmpty() ? new String[0] : hex.trim().split("\\s+");
        final byte[] out = new byte[items.length];
        for (int i = 0; i < items.length; i++) {
            out[i] = (byte) Integer.parseInt(items[i], 16);
        }
        return out;
    }

    // ------------------------------------------------------------------ определения и вызовы

    @Test
    void test_definition_and_call_byte_exact() {
        expectZ("F5 F1", """
                ORG 100h
                saferegs macro
                    push af
                    pop af
                    endm
                    saferegs
                """);
    }

    @Test
    void test_forward_reference_use() {
        expectZ("C9", """
                ORG 100h
                    late
                late macro
                    db 0C9h
                    endm
                """);
    }

    @Test
    void test_duplicate_macro_name_second_line() {
        final List<String> errors = errZ("""
                ORG 100h
                dup macro
                    db 1
                    endm
                dup macro
                    db 2
                    endm
                    dup
                """);
        assertTrue(errors.stream().anyMatch(s ->
                        s.contains("строка 5:") && s.contains("повтор имени макроса 'dup'")),
                errors::toString);
    }

    @Test
    void test_reserved_macro_name() {
        assertTrue(errZ("neg:\tmacro\n\tdb\t1\n\tendm\n")
                .stream().anyMatch(s -> s.contains("зарезервированное имя 'neg'")));
        assertTrue(errZ("local:\tmacro\n\tendm\n")
                .stream().anyMatch(s -> s.contains("зарезервированное имя 'local'")));
    }

    @Test
    void test_macro_without_name() {
        assertTrue(errZ("    macro\n    endm\n")
                .stream().anyMatch(s -> s.contains("macro: требуется ИМЯ: перед директивой")));
    }

    @Test
    void test_unclosed_macro() {
        assertTrue(errZ("mopen macro\n    db 1\n")
                .stream().anyMatch(s -> s.contains("незакрытый endm")));
    }

    @Test
    void test_stray_endm_and_local() {
        assertTrue(errZ("endm\n").stream().anyMatch(s -> s.contains("endm без определения макроса")));
        assertTrue(errZ("ORG 100h\n    local lab\n")
                .stream().anyMatch(s -> s.contains("local вне тела макроса")));
    }

    // ------------------------------------------------------------------ подстановка аргументов

    @Test
    void test_amp_param_prefix_safety() {
        // &labX не имеет права превратиться в &lab плюс хвост 'X'.
        expectZ("44 30", """
                ORG 100h
                margs macro lab,labX
                    db &labX
                    db &lab
                    endm
                    margs 30h,44h
                """);
    }

    @Test
    void test_bare_param_whole_ident_only() {
        // laboratory — другой идентификатор, параметру lab подменяться нельзя.
        expectZ("4D 30 00", """
                ORG 100h
                mpar macro lab
                    db laboratory
                    dw lab
                    endm
                laboratory equ 77
                    mpar 30h
                """);
    }

    @Test
    void test_bare_param_in_db() {
        expectZ("09", """
                ORG 100h
                mins macro insn
                    db insn
                    endm
                    mins 9
                """);
    }

    @Test
    void test_angle_bracket_single_arg() {
        // <0edh,042h> — один аргумент: запятая внутри скобок не делит список.
        expectZ("ED 42", """
                ORG 100h
                tst macro list
                    db list
                    endm
                    tst <0edh,042h>
                """);
    }

    @Test
    void test_negative_and_word_args() {
        expectZ("FF FE FF", """
                ORG 100h
                tst macro a,b
                    db a
                    dw b
                    endm
                    tst -1,-2
                """);
    }

    @Test
    void test_wrong_arg_count_reports_call_line() {
        final List<String> errors = errZ("""
                ORG 100h
                mtwo macro a,b
                    db a
                    db b
                    endm
                    mtwo 7
                """);
        assertTrue(errors.stream().anyMatch(s -> s.contains("строка 6:")
                        && s.contains("макрос mtwo: требует 2 аргумент(ов), есть 1")),
                errors::toString);
    }

    @Test
    void test_local_labels_unique_per_call() {
        expectZ("00 C3 00 01 00 C3 04 01", """
                ORG 100h
                m1 macro
                    local lab
                &lab: nop
                    jp &lab
                    endm
                    m1
                    m1
                """);
    }

    @Test
    void test_self_recursion_depth_error() {
        final List<String> errors = errZ("""
                ORG 100h
                rec macro
                    rec
                    endm
                    rec
                """);
        assertTrue(errors.stream().anyMatch(s ->
                        s.contains("превышена глубина вложенности макросов (32)")),
                errors::toString);
    }

    // ------------------------------------------------------------------ if / else / endif

    @Test
    void test_if_false_takes_else() {
        expectZ("22 33", """
                ORG 100h
                if 0
                db 11h
                else
                db 22h
                endif
                db 33h
                """);
    }

    @Test
    void test_if_nested() {
        expectZ("01 03", """
                ORG 100h
                if 1
                db 1
                if 0
                db 2
                else
                db 3
                endif
                endif
                """);
    }

    @Test
    void test_if_structure_errors() {
        assertTrue(errZ("if 1\ndb 7\n").stream().anyMatch(s -> s.contains("if без парного endif")));
        assertTrue(errZ("else\ndb 1\n").stream().anyMatch(s -> s.contains("else вне блока if")));
        assertTrue(errZ("endif\n").stream().anyMatch(s -> s.contains("endif вне блока if")));
        assertTrue(errZ("if 1\nelse\nelse\nendif\n")
                .stream().anyMatch(s -> s.contains("повторный else в блоке if")));
        assertTrue(errZ("lbl: if 1\nendif\n")
                .stream().anyMatch(s -> s.contains("метка не разрешается перед 'if'")));
    }

    @Test
    void test_error_directive_branches() {
        final List<String> errors = errZ("""
                ORG 100h
                if 1
                error 'стоп'
                endif
                if 0
                error 'нет'
                endif
                """);
        assertTrue(errors.stream().anyMatch(s -> s.contains("error: 'стоп'")), errors::toString);
        assertFalse(errors.stream().anyMatch(s -> s.contains("'нет'")), errors::toString);
    }

    @Test
    void test_error_directive_empty_text() {
        assertTrue(errZ("error\n").stream().anyMatch(s -> s.contains("error: (текст не задан)")));
    }

    // ------------------------------------------------------------------ заголовочные директивы

    @Test
    void test_header_directives_z80() {
        expectZ("01", """
                .z80
                aseg
                title demo
                .title demo2
                org 100h
                db 1
                """);
    }

    @Test
    void test_header_directives_i8080() {
        expectI("02", """
                .8080
                aseg
                org 100h
                db 2
                """);
    }

    @Test
    void test_mode_mismatch_hints() {
        final List<String> inZ80 = errI(".z80\norg 100h\ndb 1\n");
        assertTrue(inZ80.stream().anyMatch(s -> s.contains("строка 1:")
                        && s.contains("исходник другого процессора") && s.contains("AsmZ80")),
                inZ80::toString);
        final List<String> in8080 = errZ(".8080\norg 100h\ndb 1\n");
        assertTrue(in8080.stream().anyMatch(s -> s.contains("строка 1:")
                        && s.contains("исходник другого процессора") && s.contains("Asm8080")),
                in8080::toString);
    }

    @Test
    void test_unknown_dotted_directive() {
        assertTrue(errZ(".foo\n").stream().anyMatch(s -> s.contains("неизвестная команда '.foo'")));
    }

    // ------------------------------------------------------------------ rept

    @Test
    void test_rept_constant() {
        expectZ("07 07 07", """
                ORG 100h
                rept 3
                db 7
                endm
                """);
    }

    @Test
    void test_rept_count_from_label() {
        expectZ("01 02", """
                ORG 100h
                lab: db 1
                rept lab+2-$
                db 2
                endm
                """);
    }

    @Test
    void test_rept_from_equ_expression() {
        expectZ("11 11 11 11 11 11", """
                ORG 100h
                cnt equ 3
                rept cnt*2
                db 11h
                endm
                """);
    }

    @Test
    void test_rept_nested() {
        expectZ("05 05 05 05 05 05", """
                ORG 100h
                rept 2
                rept 3
                db 5
                endm
                endm
                """);
    }

    @Test
    void test_rept_zero_empty() {
        expectZ("02", """
                ORG 100h
                rept 0
                db 1
                endm
                db 2
                """);
    }

    @Test
    void test_rept_errors() {
        assertTrue(errZ("ORG 100h\nrept -1\ndb 1\nendm\n")
                .stream().anyMatch(s -> s.contains("REPT: некорректный размер -1")));
        assertTrue(errZ("rept 2\ndb 1\n")
                .stream().anyMatch(s -> s.contains("rept без парного endm")));
        assertTrue(errZ("rept\ndb 1\nendm\n")
                .stream().anyMatch(s -> s.contains("rept: нет выражения счётчика")));
    }

    @Test
    void test_rept_forward_counter() {
        // Счётчик по EQU из хвоста: на раундах разрешения rept не разворачивается,
        // строгий проход получает готовое значение.
        expectZ("11 11 11", """
                ORG 100h
                rept cnt
                db 11h
                endm
                cnt equ 3
                """);
        expectZ("21 21 21 21", """
                ORG 100h
                rept cnt - 1
                db 21h
                endm
                cnt equ 5
                """);
    }

    // ------------------------------------------------------------------ сравнения eq/ne/lt/le/gt/ge

    @Test
    void test_comparisons_all_ops() {
        expectZ("FF 00 FF 00 FF 00 FF 00 FF 00 FF 00", """
                ORG 100h
                db 3 eq 3, 3 eq 4, 3 ne 4, 3 ne 3, 2 lt 3, 3 lt 2,
                   2 le 3, 3 le 2, 3 gt 2, 2 gt 3, 3 ge 3, 2 ge 3
                """);
    }

    @Test
    void test_comparisons_precedence_case_signed() {
        // Сравнения слабее арифметики (1+1 eq 2 => истина); регистр не важен;
        // сравнение знаковое: -1 меньше 1.
        expectZ("FF FF FF", """
                ORG 100h
                db 1+1 eq 2, 5 EQ 5, -1 lt 1
                """);
    }

    @Test
    void test_comparisons_in_parentheses() {
        // Скобка поднимает разбор до уровня сравнений: внутри неё разрешены eq/ne/lt/...
        expectZ("FF 00 FF", """
                ORG 100h
                db (3 eq 3), (3 ne 3), (1 lt 2) or (4 lt 3)
                """);
        expectZ("AA", """
                ORG 100h
                size equ 120
                if (size gt 100) or (size eq 0)
                db 0AAh
                else
                db 55h
                endif
                """);
    }

    @Test
    void test_comparison_words_rejected_as_labels() {
        assertTrue(errZ("ne: db 0\n")
                .stream().anyMatch(s -> s.contains("зарезервированное имя 'ne'")));
        assertTrue(errZ("eq: db 0\n")
                .stream().anyMatch(s -> s.contains("зарезервированное имя 'eq'")));
    }

    // ------------------------------------------------------------------ диагностика и листинг

    @Test
    void test_diag_chain_body_and_call() {
        final List<String> errors = errZ("""
                ORG 100h
                mbody macro
                    mov a,b
                    endm
                    mbody
                """);
        assertTrue(errors.stream().anyMatch(s ->
                        s.contains("строка 3: неизвестная команда 'mov'")
                                && s.contains("(развёрнуто из строки 5)")),
                errors::toString);
    }

    @Test
    void test_diag_chain_nested_calls() {
        final List<String> errors = errZ("""
                ORG 100h
                mbody macro
                    mov a,b
                    endm
                mouter macro
                    mbody
                    endm
                    mouter
                """);
        assertTrue(errors.stream().anyMatch(s ->
                        s.contains("неизвестная команда 'mov'")
                                && s.contains("(развёрнуто из строки 8 → 6)")),
                errors::toString);
    }

    @Test
    void test_diag_dedupe_single_entry() {
        final List<String> errors = errZ("""
                ORG 100h
                mbody macro
                    mov a,b
                    endm
                    mbody
                """);
        assertEquals(1, errors.stream().filter(s -> s.contains("неизвестная команда")).count(),
                errors::toString);
    }

    @Test
    void test_diag_translation_structures() {
        // Новые диагностики if/rept/макросов обязаны печататься латиницей, как остальные.
        assertEquals("else outside if block",    AsmLexer.translateDiag("else вне блока if"));
        assertEquals("endif outside if block",   AsmLexer.translateDiag("endif вне блока if"));
        assertEquals("local outside macro body", AsmLexer.translateDiag("local вне тела макроса"));
        assertEquals("if without matching endif",  AsmLexer.translateDiag("if без парного endif"));
        assertEquals("rept without matching endm", AsmLexer.translateDiag("rept без парного endm"));
        assertEquals("duplicate else in if block", AsmLexer.translateDiag("повторный else в блоке if"));
        assertEquals("nested macro definitions are not supported",
                AsmLexer.translateDiag("вложенные определения макросов не поддерживаются"));
        assertTrue(AsmLexer.translateDiag("превышена глубина вложенности макросов (32)")
                .startsWith("macro nesting depth exceeded (32)"));
    }

    @Test
    void test_listing_marks_expanded_lines() {
        final AsmResult res = AsmZ80.assemble("""
                ORG 100h
                mbody macro
                    db 5
                    endm
                    mbody
                """, StandardCharsets.ISO_8859_1);
        assertTrue(res.isOk(), () -> res.getErrors().toString());
        assertTrue(res.getListing().stream().anyMatch(l -> l.contains("+3  ")),
                () -> String.join("\n", res.getListing()));
    }

    // ------------------------------------------------------------------ корпусные формы (zexall/zexdoc)

    @Test
    void test_if_inside_macro_body() {
        // Условие вычисляется в каждом развёрнутом экземпляре отдельно.
        expectZ("55", """
                ORG 100h
                tstr macro p,q
                    if p ne 0
                    db q
                    endif
                    endm
                    tstr 1,55h
                    tstr 0,66h
                """);
    }

    @Test
    void test_corpus_tstr_shape() {
        // Форма tstr из zexall.mac: local, &lab:, вложенный dss, dw &memop, охранный if.
        expectZ("ED 42 00 00 00 00 00 00 2C 83", """
                ORG 100h
                dss macro bytes,value
                    rept bytes
                    db value
                    endm
                    endm
                tstr macro insn,memop
                    local lab
                &lab: db insn
                    dss &lab+8-$,0
                    dw &memop
                    if $-&lab ne 10
                    error 'missing parameter'
                    endif
                    endm
                    tstr <0edh,042h>,0832ch
                """);
    }

    @Test
    void test_corpus_tmsg_shape() {
        // Форма tmsg из zexall.mac: строковый аргумент с запятыми и угловыми скобками,
        // ветка else с dss точек, сравнение ge.
        final String text = "<adc,sbc> hl,<bc,de,hl,sp>";
        final byte[] expected = new byte[text.length() + 5];
        for (int i = 0; i < text.length(); i++) {
            expected[i] = (byte) text.charAt(i);
        }
        expected[expected.length - 5] = '.';
        expected[expected.length - 4] = '.';
        expected[expected.length - 3] = '.';
        expected[expected.length - 2] = '.';
        expected[expected.length - 1] = '$';

        final AsmResult res = AsmZ80.assemble("""
                ORG 100h
                dss macro bytes,value
                    rept bytes
                    db value
                    endm
                    endm
                tmsg macro m
                    local lab
                &lab: db m
                    if $ ge &lab+30
                    error 'message too long'
                    else
                    dss &lab+30-$,'.'
                    endif
                    db '$'
                    endm
                    tmsg '<adc,sbc> hl,<bc,de,hl,sp>'
                """, StandardCharsets.ISO_8859_1);
        assertTrue(res.isOk(), () -> res.getErrors().toString());
        assertArrayEquals(expected, res.getImage());
    }

    @Test
    void test_i8080_dialect_parity() {
        // Тот же диалект работает у обоих ассемблеров.
        expectI("AA AA AA", """
                ORG 100h
                dss macro b,v
                    rept b
                    db v
                    endm
                    endm
                    dss 3,0AAh
                """);
        expectI("FF 00", """
                ORG 100h
                db 2 lt 3, 3 lt 2
                """);
        expectI("01 02", "ORG 100h\ndb 1,2\n");
    }
}
