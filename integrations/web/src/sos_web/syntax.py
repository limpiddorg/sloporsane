"""Deferred syntax spans for immutable historical rows, without Rich or file IO."""

from functools import lru_cache
from pygments import lex
from pygments.lexers import TextLexer
from pygments.lexers.python import PythonLexer
from pygments.token import Token

ROLES = {Token.Comment: 'comment', Token.Keyword: 'keyword', Token.Name.Function: 'function',
         Token.Name.Class: 'function', Token.Name.Decorator: 'decorator', Token.Name.Builtin: 'builtin',
         Token.Literal.String: 'string', Token.Literal.Number: 'number', Token.Operator: 'keyword'}


def role(token):
    while token not in ROLES and token.parent is not None:
        token = token.parent
    return ROLES.get(token, 'text')


def document_lines(path, source):
    # The bounded fixtures contain Python files. Do not discover third-party lexer plugins.
    lexer = (PythonLexer if path.endswith(('.py', '.pyw')) else TextLexer)(stripnl=False, ensurenl=False)
    lines = [[]]
    for token, value in lex(source, lexer):
        for index, text in enumerate(value.split('\n')):
            if index:
                lines.append([])
            if text:
                lines[-1].append({'role': role(token), 'text': text})
    return lines


@lru_cache(maxsize=12)
def syntax_lines(path, rows):
    # Lex both whole historical sides so removed lines do not corrupt after-state lexing.
    before = document_lines(path, '\n'.join(text for text, kind in rows if kind != 'added'))
    after = document_lines(path, '\n'.join(text for text, kind in rows if kind != 'removed'))
    old, new, result = 0, 0, []
    for text, kind in rows:
        spans = before[old] if kind == 'removed' else after[new]
        # Preserve the exact original row if a lexer normalizes tabs or control characters.
        result.append(spans if ''.join(span['text'] for span in spans) == text else [{'role': 'text', 'text': text}])
        old += kind != 'added'
        new += kind != 'removed'
    return result
