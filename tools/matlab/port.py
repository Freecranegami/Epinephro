import numpy as np, sys, glob
from PIL import Image
def ss(a,b,x): t=np.clip((x-a)/(b-a),0,1); return t*t*(3-2*t)
def bump(h,c,w): d=np.abs((h-c+0.5)%1-0.5); return 1-ss(0,w,d)
def mat(img, P=None):
    """img HxWx3 float 0..1 at full res (phone 2400x1080 scale). returns 1/4-res odds (skin,fol,rough,gloss)"""
    P=P or {}
    H,W,_=img.shape; h4,w4=H//4,W//4
    Y=img@np.array([.299,.587,.114],np.float32)
    ys,xs=(np.arange(h4)*4+2),(np.arange(w4)*4+2)
    taps=[];yt=[]
    for dy in (-2,0,2):
        for dx in (-2,0,2):
            taps.append(img[np.clip(ys+dy,0,H-1)][:,np.clip(xs+dx,0,W-1)]); yt.append(Y[np.clip(ys+dy,0,H-1)][:,np.clip(xs+dx,0,W-1)])
    m=np.mean(taps,0); yv=np.stack(yt); ym=yv.mean(0); ymax=yv.max(0); ymin=yv.min(0)
    te=np.clip(np.abs(yv-ym).mean(0)*12,0,1)
    if P.get('gw',1):
        sc=img[::16,::16].reshape(-1,3).mean(0); sc=sc/sc.mean(); sc=np.clip(sc,0.5,2.0)
        mm=np.clip(m/sc*(0.5+0.5*P.get('gwk',1.0))+m*(0.5-0.5*P.get('gwk',1.0)),0,None) if False else m/(1+(sc-1)*P.get('gwk',0.8))
    else: mm=m
    m=mm
    mx=m.max(-1); mn=m.min(-1); sat=(mx-mn)/(mx+1e-3); dd=mx-mn+1e-4
    r,g,b=m[...,0],m[...,1],m[...,2]
    h=np.where(mx==r,((g-b)/dd/6)%1,np.where(mx==g,(2+(b-r)/dd)/6,(4+(r-g)/dd)/6))
    p=lambda k,d: P.get(k,d)
    hard=ss(.32,.55,ymax-ymin)
    skin=bump(h,.065,.06)*ss(.1,.2,sat)*(1-ss(.6,.8,sat))*ss(.1,.22,ym)*(1-ss(.3,.65,te))*(1-hard)
    fol=bump(h,.27,.22)*ss(.1,.22,sat)*(1-ss(.7,.9,sat))*ss(.08,.25,te)*(1-hard)*(1-0.8*bump(h,.065,.06))
    rough=ss(.22,.45,te)*(1-ss(.6,.9,te))*(1-hard)*(1-np.maximum(skin,fol))
    gloss=ss(.1,.3,ymax-ym)*ss(.45,.75,ymax)*(1-fol)*(1-hard)
    # no-depth sky rule
    yy=(np.arange(h4)/h4)[:,None]*np.ones((1,w4))
    sky=ss(.6,.35,yy)*(1-ss(.05,.15,te))*ss(.5,.7,ym)*(1-ss(.3,.4,sat))
    skin=skin*np.clip(0.045/max(float(skin.mean()),0.045),0,1)
    w=np.stack([skin,fol,rough,gloss],-1); s=w.sum(-1,keepdims=True); w=np.where(s>1,w/np.maximum(s,1e-6),w)
    return w*(1-sky[...,None]), sky, dict(te=te,sat=sat,ym=ym,h=h,hard=hard)
def overlay(img,w,sky=None,k=0.6):
    H,W,_=img.shape; h4,w4=w.shape[:2]
    cols=np.array([[1,.55,.65],[.2,.9,.2],[.9,.6,.2],[.2,.9,1]],np.float32)
    col=(w[...,None]*cols).sum(2)
    from scipy.ndimage import zoom
    def up(x): x=zoom(x,4,order=1); return np.pad(x,((0,max(0,H-x.shape[0])),(0,max(0,W-x.shape[1]))),mode='edge')[:H,:W]
    colU=np.stack([up(col[...,i]) for i in range(3)],-1)
    a=np.clip(up(w.sum(-1)),0,1)[...,None]
    return img*(1-k*a)+colU*k*a
if __name__=='__main__':
    import os
    D='/mnt/user-data/attachments/0398cf6f-b6b1-5e33-8755-175d1e709997/'
    names=sys.argv[1:]
    outs=[]
    for n in names:
        im=Image.open(D+n).convert('RGB'); 
        tw=2400; im=im.resize((tw,int(im.height*tw/im.width)))
        a=np.asarray(im,np.float32)/255; w,sky,_=mat(a); o=overlay(a,w)
        pair=np.hstack([a,o]); outs.append(Image.fromarray((pair*255).astype(np.uint8)).resize((1600,int(1600*pair.shape[0]/pair.shape[1]))))
    Image.fromarray(np.vstack([np.asarray(o) for o in outs])).save('/home/claude/train/ov.jpg',quality=88)
