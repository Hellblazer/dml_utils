CREATE OR REPLACE FUNCTION dml_utils_lib.mask_sql_non_code(
    i_sql_text dml_utils_data.non_null_text
)
    RETURNS text
    LANGUAGE plpgsql
    IMMUTABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
    SET standard_conforming_strings = on
AS
$$
DECLARE
    l_characters    text[];
    l_masked        text[];
    l_length        integer;
    l_position      integer := 1;
    l_character     text;
    l_next          text;
    l_state         text    := 'code';
    l_block_depth   integer := 0;
    l_dollar_tag    text;
    l_tag_position  integer;
    l_tag_character text;
    l_tag_end       integer;
    l_tag_valid     boolean;
    l_code          integer;
    l_previous_code integer;
    l_escape_quote  boolean := false;
    l_result        text;
BEGIN
    -- Turn every character that is not executable SQL into a space, preserving
    -- the text's length and character positions. Comments, single-quoted
    -- literals (including E'...'), quoted identifiers and dollar-quoted bodies
    -- are masked, so a substring search or replacement on the result sees only
    -- code. The lexical states mirror assert_single_statement; standard
    -- conforming strings are pinned so the scanner and the statement that
    -- renders/executes the SQL interpret backslashes the same way.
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
                IF l_character = '-' AND l_next = '-' THEN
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
                ELSIF l_character = '''' THEN
                    l_masked[l_position] := ' ';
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
                            FOR l_mask_position IN l_position..l_tag_end
                                LOOP
                                    l_masked[l_mask_position] := ' ';
                                END LOOP;
                            l_state := 'dollar_quote';
                            l_position := l_tag_end;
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
                IF pg_catalog.substr(i_sql_text, l_position,
                                     pg_catalog.length(l_dollar_tag)) = l_dollar_tag
                THEN
                    FOR l_mask_position IN l_position..l_position
                                                           + pg_catalog.length(l_dollar_tag) - 1
                        LOOP
                            l_masked[l_mask_position] := ' ';
                        END LOOP;
                    l_position := l_position + pg_catalog.length(l_dollar_tag) - 1;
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

    IF l_state IN ('single_quote', 'double_quote', 'dollar_quote', 'block_comment') THEN
        RAISE EXCEPTION 'i_sql_text ends inside an unterminated %',
            CASE l_state
                WHEN 'single_quote' THEN 'string literal'
                WHEN 'double_quote' THEN 'quoted identifier'
                WHEN 'dollar_quote' THEN 'dollar-quoted body'
                ELSE 'block comment'
                END
            USING ERRCODE = '22023',
                HINT = 'close the construct or remove it before calling the guard';
    END IF;

    l_result := '';
    FOR l_result_position IN 1..l_length
        LOOP
            l_result := l_result || l_masked[l_result_position];
        END LOOP;
    RETURN l_result;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.mask_sql_non_code IS
    'Returns i_sql_text with every non-code character replaced by a space while '
        'preserving length and character positions: comments, single-quoted '
        'literals (including E''...''), quoted identifiers and dollar-quoted '
        'bodies are masked. Rejects text ending inside an unterminated literal, '
        'quoted identifier, dollar-quoted body or block comment with 22023. Scans '
        'with standard_conforming_strings = on semantics.';
