r"""极简 JSON5 解析器（纯标准库，不 eval）。

GKD 订阅的 dist/*.json5 是 JS 对象字面量风格：无引号 key、单引号字符串、
尾随逗号。直接 eval 等于执行别人仓库里的代码，所以这里自己写词法 + 递归下降。

只实现这份文件真实用到的子集：对象、数组、单/双引号字符串、数字、
true/false/null、尾逗号、// 与 /* */ 注释。不做 \x 转义、不做多行字符串。
"""


class Json5Error(ValueError):
    pass


class _Lexer:
    def __init__(self, src):
        self.s = src
        self.i = 0
        self.n = len(src)

    def _skip(self):
        s, n = self.s, self.n
        while self.i < n:
            c = s[self.i]
            if c in ' \t\r\n\u00a0\ufeff':
                self.i += 1
            elif c == '/' and self.i + 1 < n and s[self.i + 1] == '/':
                j = s.find('\n', self.i)
                self.i = n if j < 0 else j + 1
            elif c == '/' and self.i + 1 < n and s[self.i + 1] == '*':
                j = s.find('*/', self.i + 2)
                self.i = n if j < 0 else j + 2
            else:
                return

    def peek(self):
        self._skip()
        return self.s[self.i] if self.i < self.n else ''

    def value(self):
        c = self.peek()
        if c == '{':
            return self._object()
        if c == '[':
            return self._array()
        if c in '"\'':
            return self._string()
        return self._scalar()

    def _object(self):
        self.i += 1  # {
        out = {}
        while True:
            c = self.peek()
            if c == '}':
                self.i += 1
                return out
            if c == '':
                raise Json5Error('对象未闭合')
            if c in '"\'':
                k = self._string()
            else:
                k = self._ident()
            if self.peek() != ':':
                raise Json5Error('第 %d 字符：期望冒号，实际 %r' % (self.i, self.peek()))
            self.i += 1
            out[k] = self.value()
            c = self.peek()
            if c == ',':
                self.i += 1
            elif c != '}':
                raise Json5Error('第 %d 字符：对象里期望 , 或 }，实际 %r' % (self.i, c))

    def _array(self):
        self.i += 1  # [
        out = []
        while True:
            c = self.peek()
            if c == ']':
                self.i += 1
                return out
            if c == '':
                raise Json5Error('数组未闭合')
            out.append(self.value())
            c = self.peek()
            if c == ',':
                self.i += 1
            elif c != ']':
                raise Json5Error('第 %d 字符：数组里期望 , 或 ]，实际 %r' % (self.i, c))

    def _string(self):
        quote = self.s[self.i]
        self.i += 1
        buf = []
        s, n = self.s, self.n
        while self.i < n:
            c = s[self.i]
            if c == quote:
                self.i += 1
                return ''.join(buf)
            if c == '\\':
                self.i += 1
                if self.i >= n:
                    break
                e = s[self.i]
                if e == 'u':
                    hex4 = s[self.i + 1:self.i + 5]
                    try:
                        buf.append(chr(int(hex4, 16)))
                    except ValueError:
                        raise Json5Error('非法 \\u 转义：%r' % hex4)
                    self.i += 5
                    continue
                mapping = {'n': '\n', 't': '\t', 'r': '\r', 'b': '\b', 'f': '\f',
                           'v': '\v', '0': '\0', '\n': '', '\r': ''}
                if e in mapping:
                    buf.append(mapping[e])
                else:
                    buf.append(e)
                self.i += 1
                continue
            buf.append(c)
            self.i += 1
        raise Json5Error('字符串未闭合')

    def _ident(self):
        start = self.i
        s, n = self.s, self.n
        while self.i < n:
            c = s[self.i]
            if c.isalnum() or c in '_$':
                self.i += 1
            else:
                break
        if self.i == start:
            raise Json5Error('第 %d 字符：无法识别的字符 %r' % (self.i, self.peek()))
        return s[start:self.i]

    def _scalar(self):
        start = self.i
        s, n = self.s, self.n
        while self.i < n and s[self.i] not in ',}] \t\r\n':
            self.i += 1
        tok = s[start:self.i]
        if tok == 'true':
            return True
        if tok == 'false':
            return False
        if tok in ('null', 'undefined'):
            return None
        try:
            if any(ch in tok for ch in '.eE') and not tok.lower().startswith('0x'):
                return float(tok)
            return int(tok, 0)
        except ValueError:
            # JSON5 允许 +Infinity / NaN，这里按原样字符串返回，不影响规则解析
            return tok


def loads(src):
    lx = _Lexer(src)
    v = lx.value()
    if lx.peek() != '':
        raise Json5Error('第 %d 字符：顶层值之后还有内容' % lx.i)
    return v
