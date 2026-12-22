"""Karoo Extension Library carousel images in Homewind's comic style (own drawings).
Usage: python3 gen.py [outdir]   needs playwright + the font Anton (SIL OFL) installed."""
import math, sys, os
from playwright.sync_api import sync_playwright
INK,PINK,YEL,MINT="#0B0B0F","#F00F66","#FFD12E","#BFF5DC"
ROSE,SKY,BLUE="#FCE3EA","#E6EDFD","#5B8DEF"
def defs(): return f'''<defs>
<pattern id="bg" width="10" height="10" patternUnits="userSpaceOnUse"><circle cx="5" cy="5" r="1" fill="#9FE3C6"/></pattern>
<pattern id="ht" width="5" height="5" patternUnits="userSpaceOnUse"><circle cx="2.5" cy="2.5" r="1.35" fill="{INK}"/></pattern>
</defs><rect width="480" height="800" fill="{MINT}"/><rect width="480" height="800" fill="url(#bg)"/>'''
def head():
    t=lambda dx,dy,c:f'<text x="{21+dx}" y="{131+dy}" textLength="437" lengthAdjust="spacingAndGlyphs" font-family="Anton" font-size="88" fill="{c}">HOMEWIND.IO</text>'
    return t(-3,0,PINK)+t(3,3,YEL)+t(0,0,INK)
def lines(x,y,flip=1,n=3):
    return ''.join(f'<path d="M{x+flip*(4 if i==1 else 0)},{y+i*12} h{flip*20}" stroke="{INK}" stroke-width="3.4" stroke-linecap="round"/>' for i in range(n))
def fan_xiaomi():
    r=58; cy=-46
    blades=''.join(f'<path transform="rotate({k*360/7})" d="M-4,-15 C-13,-26 -17,-40 -8,-49 C2,-51 13,-48 17,-41 C15,-31 7,-24 4,-14 Z" fill="{PINK}" stroke="{INK}" stroke-width="3.2" stroke-linejoin="round"/>' for k in range(7))
    return f'''<g><circle cx="8" cy="{cy+8}" r="{r+3}" fill="url(#ht)"/><path d="M4,14 h12 v88 h-12z" fill="url(#ht)"/><rect x="-42" y="102" width="98" height="10" fill="url(#ht)"/>
<rect x="-5.5" y="{cy+r}" width="11" height="90" fill="#fff" stroke="{INK}" stroke-width="4"/>
<rect x="-47" y="92" width="94" height="13" rx="6.5" fill="#fff" stroke="{INK}" stroke-width="4"/>
<g transform="translate(0,{cy})"><circle r="{r+4}" fill="#fff" stroke="{INK}" stroke-width="4.6"/><circle r="{r-3}" fill="none" stroke="#C9C9D2" stroke-width="1.6"/>{blades}
<circle r="14" fill="#fff" stroke="{INK}" stroke-width="4"/><circle r="5.5" fill="{PINK}" stroke="{INK}" stroke-width="2.6"/></g>
{lines(-92,cy-14)}{lines(92,cy-14,-1)}</g>'''
def fan_dyson():
    return f'''<g><rect x="-18" y="-104" width="56" height="160" rx="28" fill="url(#ht)"/><rect x="-18" y="62" width="54" height="58" rx="8" fill="url(#ht)"/>
<rect x="-14" y="46" width="28" height="22" fill="#fff" stroke="{INK}" stroke-width="4"/><circle cy="57" r="3.6" fill="{BLUE}" stroke="{INK}" stroke-width="2"/>
<rect x="-28" y="-112" width="56" height="160" rx="28" fill="#fff" stroke="{INK}" stroke-width="4.6"/><rect x="-22.5" y="-106.500" width="45" height="149" rx="22.500" fill="none" stroke="{PINK}" stroke-width="3"/>
<rect x="-17" y="-101" width="34" height="138" rx="17" fill="{SKY}" stroke="{INK}" stroke-width="4"/><path d="M-8,-76 v78" stroke="#fff" stroke-width="4" stroke-linecap="round"/>
<rect x="-26" y="62" width="52" height="52" rx="8" fill="#fff" stroke="{INK}" stroke-width="4.6"/><rect x="-18" y="70" width="36" height="36" rx="3" fill="#C9C9D2"/><rect x="-18" y="70" width="36" height="36" fill="url(#ht)" opacity=".3"/>
{lines(-72,-58)}{lines(78,-34,-1)}</g>'''
def shifting():
    """H-pattern gate with the lever in 3rd gear."""
    X=(-40,0,40); slot="M-40,-44 V44 M0,-44 V44 M40,-44 V44 M-40,0 H40"
    num=lambda x,y,t:f'<text x="{x}" y="{y}" text-anchor="middle" font-family="Anton" font-size="21" fill="{INK}">{t}</text>'
    nums=''.join(num(X[k],-69,2*k+1)+num(X[k],84,2*k+2) for k in range(3))
    return f'''<g transform="translate(0,-2)"><rect x="-62" y="-88" width="142" height="198" rx="16" fill="url(#ht)"/><rect x="-71" y="-101" width="142" height="198" rx="16" fill="#fff" stroke="{INK}" stroke-width="4.6"/>
{nums}<path d="{slot}" fill="none" stroke="{INK}" stroke-width="17" stroke-linecap="round" stroke-linejoin="round"/><path d="{slot}" fill="none" stroke="#C9C9D2" stroke-width="8" stroke-linecap="round" stroke-linejoin="round"/>
<circle cx="8" cy="-31" r="24" fill="url(#ht)"/><circle cy="-38" r="23" fill="{PINK}" stroke="{INK}" stroke-width="4.6"/><path d="M-12,-45 A14,14 0 0 1 -2,-53" fill="none" stroke="#fff" stroke-width="5" stroke-linecap="round"/></g>'''
def steering():
    bar="M-52,60 C-76,62 -84,40 -80,18 C-77,0 -66,-4 -52,-4 L52,-4 C66,-4 77,0 80,18 C84,40 76,62 52,60"
    def arc(s): # curved arrow over the bar, s=-1 left, 1 right
        return f'<g transform="scale({s},1)"><path d="M16,-80 C40,-80 58,-70 68,-54" fill="none" stroke="{INK}" stroke-width="16"/><path d="M50,-49 L82,-60 L80,-26 Z" fill="{PINK}" stroke="{INK}" stroke-width="4.4" stroke-linejoin="round"/><path d="M18,-80 C40,-80 56,-71 66,-56" fill="none" stroke="{PINK}" stroke-width="7.6"/></g>'
    return f'''<g transform="translate(0,6) scale(.9)">{arc(-1)}{arc(1)}<g transform="rotate(-9)">
<path d="{bar}" transform="translate(8,9)" fill="none" stroke="url(#ht)" stroke-width="19" stroke-linecap="round"/>
<path d="{bar}" fill="none" stroke="{INK}" stroke-width="21" stroke-linecap="round"/><path d="{bar}" fill="none" stroke="#fff" stroke-width="12" stroke-linecap="round"/>
<path d="M-52,60 C-76,62 -84,40 -80,18 C-77,0 -66,-4 -52,-4 M52,-4 C66,-4 77,0 80,18 C84,40 76,62 52,60" fill="none" stroke="{PINK}" stroke-width="12" stroke-linecap="round"/>
<path d="M-46,-14 v20 M46,-14 v20" stroke="{INK}" stroke-width="4"/>
<rect x="-19" y="-30" width="50" height="76" rx="8" fill="url(#ht)"/><rect x="-25" y="-38" width="50" height="76" rx="8" fill="{INK}"/><rect x="-18" y="-30" width="36" height="56" rx="2" fill="{MINT}"/>
<path d="M-12,-2 l9,-8 v16z M12,-2 l-9,-8 v16z" fill="{INK}"/><path d="M-8,32 h16" stroke="#fff" stroke-width="3" stroke-linecap="round"/></g></g>'''
def card(cx,cy,w,h,rot,inner,shadow,art,sc=1,ay=0,so=(9,8)):
    x,y=-w/2,-h/2
    return f'''<g transform="translate({cx},{cy}) rotate({rot})"><rect x="{x+so[0]}" y="{y+so[1]}" width="{w}" height="{h}" fill="{shadow}"/><rect x="{x}" y="{y}" width="{w}" height="{h}" fill="#fff" stroke="{INK}" stroke-width="4.6"/>
<rect x="{x+12}" y="{y+12}" width="{w-24}" height="{h-24}" fill="{inner}"/><g transform="translate(0,{ay}) scale({sc})">{art}</g></g>'''
def label(cx,cy,t,fill,rot,fs=44,w=None):
    w=w or max(3.4,len(t)-.6*t.count("I"))*fs*.5+34; h=fs*1.44; b=5 if fs>36 else 4
    return f'''<g transform="translate({cx},{cy}) rotate({rot})"><rect x="{-w/2+b}" y="{-h/2+b}" width="{w}" height="{h}" fill="{INK}" stroke="{INK}" stroke-width="3"/><rect x="{-w/2}" y="{-h/2}" width="{w}" height="{h}" fill="{fill}" stroke="{INK}" stroke-width="{b-.6}"/>
<text y="{fs*.43}" text-anchor="middle" font-family="Anton" font-size="{fs}" letter-spacing=".4" fill="{INK}">{t}</text></g>'''
def panels(cx,cy,w,h,rot,shadow,a,b,side):
    """One card with two comic panels: shifting and steering belong to both labels. a, b = (fill, art, scale)."""
    x,y,m=-w/2,-h/2,12; iw,ih=w-2*m,h-2*m
    if side: r=[(x+m,y+m,iw/2,ih),(x+m+iw/2,y+m,iw/2,ih)]; cut=f'M0,{y+m} v{ih}'
    else: r=[(x+m,y+m,iw,ih/2),(x+m,y+m+ih/2,iw,ih/2)]; cut=f'M{x+m},0 h{iw}'
    p=''.join(f'<rect x="{q[0]}" y="{q[1]}" width="{q[2]}" height="{q[3]}" fill="{f}"/><g transform="translate({q[0]+q[2]/2},{q[1]+q[3]/2+dy}) scale({sc})">{art}</g>' for q,(f,art,sc,dy) in zip(r,(a,b)))
    return f'''<g transform="translate({cx},{cy}) rotate({rot})"><rect x="{x+9}" y="{y+8}" width="{w}" height="{h}" fill="{shadow}"/><rect x="{x}" y="{y}" width="{w}" height="{h}" fill="#fff" stroke="{INK}" stroke-width="4.6"/>{p}<path d="{cut}" stroke="{INK}" stroke-width="4.6"/></g>'''
def ride():
    return (defs()+head()+f'<text x="240" y="180" text-anchor="middle" font-family="Anton" font-size="30" letter-spacing="1" fill="{INK}">VIRTUAL RIDE CONTROL</text>'
     +panels(237,456,372,500,-2.5,PINK,(SKY,steering(),1.32,2),(ROSE,shifting(),.93,-10),False)
     +label(128,716,"ZWIFT",YEL,-5)+label(362,706,"OBC","#fff",4))
def four():
    W,H=204,264
    return (defs()+head()
     +card(121,307,W,H,-3,ROSE,PINK,fan_xiaomi(),.84,-8)+card(357,319,W,H,2.5,SKY,BLUE,fan_dyson(),.84,-12)
     +panels(236,618,434,262,-1.5,PINK,(SKY,shifting(),.92,-12),(ROSE,steering(),1.02,-12),True)
     +label(92,446,"XIAOMI",YEL,-5,30)+label(392,456,"DYSON","#fff",4,30)+label(180,752,"ZWIFT","#fff",3,30)+label(296,750,"OBC",YEL,-4,30))
imgs={"preview-ride-control":ride(),"preview-all":four()}
out=sys.argv[1] if len(sys.argv)>1 else "."
with sync_playwright() as p:
    b=p.chromium.launch(); g=b.new_page(viewport={"width":480,"height":800})
    for n,s in imgs.items():
        svg=f'<svg xmlns="http://www.w3.org/2000/svg" width="480" height="800" viewBox="0 0 480 800">{s}</svg>'
        open(os.path.join(out,n+".svg"),"w").write(svg)
        g.set_content("<style>body{margin:0}svg{display:block}</style>"+svg); g.evaluate("document.fonts.ready"); g.screenshot(path=os.path.join(out,n+".jpg"),type="jpeg",quality=93)
