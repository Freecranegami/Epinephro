import numpy as np, glob, random
from PIL import Image, ImageFilter
from scipy import ndimage as ndi
random.seed(3)
S=256
def tile_from(files, rotate_to_x=False):
    acc=np.zeros((S,S),np.float32); n=0
    for f in files:
        im=Image.open(f).convert('L'); a=np.asarray(im,np.float32)/255
        a=ndi.zoom(a,S/ a.shape[0]*1.0,order=1)[:S,:S]            # 200 -> 256
        a=a-ndi.gaussian_filter(a,6)                               # keep only fine detail
        if rotate_to_x:
            gy,gx=np.gradient(ndi.gaussian_filter(a,1.5)); jxx,jyy,jxy=(gx*gx).mean(),(gy*gy).mean(),(gx*gy).mean()
            th=0.5*np.arctan2(2*jxy,jxx-jyy)                       # gradient direction; grain runs across it
            a=ndi.rotate(a,np.degrees(th),reshape=False,mode='reflect',order=1)  # gradients -> x, grain along y
            a=np.rot90(a)                                           # grain along x
        acc+=a; n+=1
    a=acc/max(n,1)
    # seamless: cross-fade with half-rolled copy using a window that is 0 at the borders
    w=np.hanning(S).astype(np.float32); W=np.outer(w,w)**0.5
    r=np.roll(np.roll(a,S//2,0),S//2,1)
    t=W*a+(1-W)*r
    t=(t-t.mean())/(t.std()+1e-6)
    return t
def pick(c,k): 
    fs=sorted(glob.glob(f'/home/claude/data/kth/KTH/test1/{c}/*.png')); return random.sample(fs,min(k,len(fs)))
# one image per tile gives real structure; averaging many washes it out, so use 1-2
chans=[tile_from(pick('wood',1),True), tile_from(pick('aluminium_foil',1)), tile_from(pick('lettuce_leaf',1)), tile_from(pick('cork',1))]
out=np.zeros((S,S,4),np.uint8)
for i,t in enumerate(chans):
    out[...,i]=np.clip(128+t*38,0,255)          # std ~0.15 around 0.5
Image.fromarray(out,'RGBA').save('/home/claude/train/EpiDetail.png')
Image.fromarray(np.hstack([out[...,i] for i in range(4)])).save('/home/claude/train/preview.png')
print('ok')
