CREATE OR REPLACE FUNCTION dml_utils_lib.scan_sql_lexical(
    i_sql_text dml_utils_data.non_null_text,
    OUT o_mask text,
    OUT o_state text,
    OUT o_has_statement boolean,
    OUT o_statement_error text
)
    RETURNS record
    LANGUAGE plpgsql
    IMMUTABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
    SET standard_conforming_strings = on
AS
$$
DECLARE
    l_characters        text[];
    l_masked            text[];
    l_length            integer;
    l_position          integer := 1;
    l_character         text;
    l_next              text;
    l_state             text    := 'code';
    l_block_depth       integer := 0;
    l_dollar_tag        text;
    l_dollar_tag_chars  text[];
    l_dollar_tag_length integer;
    l_tag_match         boolean;
    l_tag_position      integer;
    l_tag_character     text;
    l_tag_end           integer;
    l_tag_valid         boolean;
    l_code              integer;
    l_previous_code     integer;
    l_escape_quote      boolean := false;
    l_prefix_length     integer := 0;
    l_has_statement     boolean := false;
    l_terminated        boolean := false;
    l_result            text;
BEGIN
    -- One lexical state machine shared by assert_single_statement and
    -- mask_sql_non_code. Comments, single-quoted literals (including E'...'),
    -- quoted identifiers and dollar-quoted bodies are masked to spaces while
    -- preserving text length and character positions. The statement flags
    -- mirror assert_single_statement's scan order so both public routines keep
    -- their exact diagnostics and error precedence.
    l_characters := pg_catalog.string_to_array(i_sql_text, NULL);
    l_masked := l_characters;
    l_length := coalesce(pg_catalog.array_length(l_characters, 1), 0);

    WHILE l_position <= l_length
        LOOP
            l_character := l_characters[l_position];
            l_next := CASE
                          WHEN l_position < l_length THEN l_characters[l_position + 1]
                END;

            IF l_state = 'code' THEN
                IF l_character = ';' THEN
                    IF l_terminated THEN
                        IF o_statement_error IS NULL THEN
                            o_statement_error := 'second_terminator';
                        END IF;
                    ELSE
                        l_terminated := true;
                    END IF;
                ELSIF l_character = '-' AND l_next = '-' THEN
                    l_masked[l_position] := ' ';
                    l_masked[l_position + 1] := ' ';
                    l_state := 'line_comment';
                    l_position := l_position + 1;
                ELSIF l_character = '/' AND l_next = '*' THEN
                    l_masked[l_position] := ' ';
                    l_masked[l_position + 1] := ' ';
                    l_state := 'block_comment';
                    l_block_depth := 1;
                    l_position := l_position + 1;
                ELSE
                    IF l_terminated
                        AND l_character NOT IN (E' ', E'\t', E'\n', E'\r', E'\f', E'\v')
                    THEN
                        IF o_statement_error IS NULL THEN
                            o_statement_error := 'trailing_code';
                        END IF;
                    END IF;

                    IF l_character NOT IN (E' ', E'\t', E'\n', E'\r', E'\f', E'\v') THEN
                        l_has_statement := true;

                        IF l_character = '''' THEN
                            -- Mask the literal prefix (E/B/X or U&) together with
                            -- the quote so the mask contains only executable code.
                            l_prefix_length := 0;
                            IF l_position > 1 THEN
                                IF l_characters[l_position - 1] IN ('e', 'E', 'b', 'B', 'x', 'X')
                                    AND (l_position = 2
                                        OR l_characters[l_position - 2] !~ '^[A-Za-z0-9_$]$')
                                THEN
                                    l_prefix_length := 1;
                                ELSIF l_position > 2
                                    AND l_characters[l_position - 1] = '&'
                                    AND l_characters[l_position - 2] IN ('u', 'U')
                                    AND (l_position = 3
                                        OR l_characters[l_position - 3] !~ '^[A-Za-z0-9_$]$')
                                THEN
                                    l_prefix_length := 2;
                                END IF;
                            END IF;
                            FOR l_mask_position IN (l_position - l_prefix_length)..l_position
                                LOOP
                                    l_masked[l_mask_position] := ' ';
                                END LOOP;
                            l_state := 'single_quote';
                            l_previous_code := CASE
                                                   WHEN l_position > 2 THEN pg_catalog.ascii(
                                                           l_characters[l_position - 2])
                                END;
                            l_escape_quote := l_position > 1
                                AND l_characters[l_position - 1] IN ('e', 'E')
                                AND (l_position = 2
                                    OR NOT ((l_previous_code BETWEEN 48 AND 57)
                                        OR (l_previous_code BETWEEN 65 AND 90)
                                        OR (l_previous_code BETWEEN 97 AND 122)
                                        OR l_previous_code IN (36, 95)
                                        OR l_previous_code >= 128));
                        ELSIF l_character = '"' THEN
                            l_masked[l_position] := ' ';
                            l_state := 'double_quote';
                        ELSIF l_character = '$' THEN
                            l_previous_code := CASE
                                                   WHEN l_position > 1 THEN pg_catalog.ascii(
                                                           l_characters[l_position - 1])
                                END;
                            IF l_position = 1
                                OR NOT ((l_previous_code BETWEEN 48 AND 57)
                                    OR (l_previous_code BETWEEN 65 AND 90)
                                    OR (l_previous_code BETWEEN 97 AND 122)
                                    OR l_previous_code IN (36, 95)
                                    OR l_previous_code >= 128)
                            THEN
                                l_tag_position := l_position + 1;
                                l_tag_end := NULL;
                                l_tag_valid := true;
                                WHILE l_tag_position <= l_length
                                    LOOP
                                        l_tag_character := l_characters[l_tag_position];
                                        IF l_tag_character = '$' THEN
                                            l_tag_end := l_tag_position;
                                            EXIT;
                                        END IF;
                                        l_code := pg_catalog.ascii(l_tag_character);
                                        IF l_tag_position = l_position + 1 THEN
                                            l_tag_valid :=
                                                    (l_code BETWEEN 65 AND 90)
                                                        OR (l_code BETWEEN 97 AND 122)
                                                        OR l_code = 95
                                                        OR l_code >= 128;
                                        ELSE
                                            l_tag_valid :=
                                                    (l_code BETWEEN 48 AND 57)
                                                        OR (l_code BETWEEN 65 AND 90)
                                                        OR (l_code BETWEEN 97 AND 122)
                                                        OR l_code = 95
                                                        OR l_code >= 128;
                                        END IF;
                                        EXIT WHEN NOT l_tag_valid;
                                        l_tag_position := l_tag_position + 1;
                                    END LOOP;

                                IF l_tag_valid AND l_tag_end IS NOT NULL THEN
                                    l_dollar_tag := pg_catalog.substr(
                                            i_sql_text, l_position,
                                            l_tag_end - l_position + 1);
                                    l_dollar_tag_length := pg_catalog.length(l_dollar_tag);
                                    l_dollar_tag_chars := pg_catalog.string_to_array(
                                            l_dollar_tag, NULL);
                                    FOR l_mask_position IN l_position..l_tag_end
                                        LOOP
                                            l_masked[l_mask_position] := ' ';
                                        END LOOP;
                                    l_state := 'dollar_quote';
                                    l_position := l_tag_end;
                                END IF;
                            END IF;
                        END IF;
                    END IF;
                END IF;
            ELSIF l_state = 'single_quote' THEN
                l_masked[l_position] := ' ';
                IF l_character = E'\\' AND l_escape_quote THEN
                    IF l_position < l_length THEN
                        l_masked[l_position + 1] := ' ';
                    END IF;
                    l_position := l_position + 1;
                ELSIF l_character = '''' THEN
                    IF l_next = '''' THEN
                        l_masked[l_position + 1] := ' ';
                        l_position := l_position + 1;
                    ELSE
                        l_state := 'code';
                    END IF;
                END IF;
            ELSIF l_state = 'double_quote' THEN
                l_masked[l_position] := ' ';
                IF l_character = '"' THEN
                    IF l_next = '"' THEN
                        l_masked[l_position + 1] := ' ';
                        l_position := l_position + 1;
                    ELSE
                        l_state := 'code';
                    END IF;
                END IF;
            ELSIF l_state = 'dollar_quote' THEN
                l_tag_match := (l_position + l_dollar_tag_length - 1 <= l_length);
                IF l_tag_match THEN
                    FOR l_tag_offset IN 0..l_dollar_tag_length - 1
                        LOOP
                            IF l_characters[l_position + l_tag_offset] IS DISTINCT FROM l_dollar_tag_chars[l_tag_offset + 1]
                            THEN
                                l_tag_match := false;
                                EXIT;
                            END IF;
                        END LOOP;
                END IF;
                IF l_tag_match THEN
                    FOR l_mask_position IN l_position..l_position
                                                           + l_dollar_tag_length - 1
                        LOOP
                            l_masked[l_mask_position] := ' ';
                        END LOOP;
                    l_position := l_position + l_dollar_tag_length - 1;
                    l_state := 'code';
                ELSE
                    l_masked[l_position] := ' ';
                END IF;
            ELSIF l_state = 'line_comment' THEN
                l_masked[l_position] := ' ';
                IF l_character IN (E'\n', E'\r') THEN
                    l_state := 'code';
                END IF;
            ELSIF l_state = 'block_comment' THEN
                l_masked[l_position] := ' ';
                IF l_character = '/' AND l_next = '*' THEN
                    l_masked[l_position + 1] := ' ';
                    l_block_depth := l_block_depth + 1;
                    l_position := l_position + 1;
                ELSIF l_character = '*' AND l_next = '/' THEN
                    l_masked[l_position + 1] := ' ';
                    l_block_depth := l_block_depth - 1;
                    l_position := l_position + 1;
                    IF l_block_depth = 0 THEN
                        l_state := 'code';
                    END IF;
                END IF;
            END IF;

            l_position := l_position + 1;
        END LOOP;

    -- Build the mask with immutable string_agg (array_to_string is only
    -- STABLE, which would violate this routine's IMMUTABLE contract).
    SELECT pg_catalog.string_agg(masked.character, '' ORDER BY masked.position)
    INTO l_result
    FROM pg_catalog.unnest(l_masked) WITH ORDINALITY
             AS masked(character, position);
    o_mask := COALESCE(l_result, '');
    o_state := l_state;
    o_has_statement := l_has_statement;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.scan_sql_lexical IS
    'Shared lexical scanner behind assert_single_statement and '
        'mask_sql_non_code: returns the length-preserving code mask (comments, '
        'single-quoted literals including E''...'', quoted identifiers and '
        'dollar-quoted bodies blanked), the final lexical state, whether any '
        'statement code was seen, and the first statement-protocol error '
        '(second_terminator or trailing_code) for the public wrappers to raise. '
        'Scans with standard_conforming_strings = on semantics.';
