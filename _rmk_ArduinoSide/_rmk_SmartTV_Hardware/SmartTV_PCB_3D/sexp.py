"""Minimal reader for KiCad's text format: returns nested Python lists."""
import re
TOK=re.compile(r'"((?:[^"\\]|\\.)*)"|([()])|([^\s()"]+)')
def load(path):
    st=[[]]
    for m in TOK.finditer(open(path,encoding='utf8').read()):
        s,p,a=m.groups()
        if p=='(': st.append([])
        elif p==')': x=st.pop(); st[-1].append(x)
        else: st[-1].append(a if a is not None else s.replace('\\"','"'))
    return st[0][0]
def subs(n,k): return [x for x in n if isinstance(x,list) and x and x[0]==k]
def sub(n,k): r=subs(n,k); return r[0] if r else None
def nums(n): return [float(v) for v in n[1:] if not isinstance(v,list)]
