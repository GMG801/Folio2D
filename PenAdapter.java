package app.folio.flat;

import android.graphics.Canvas;
import com.onyx.android.sdk.api.device.epd.EpdController;
import com.onyx.android.sdk.api.device.epd.UpdateMode;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.View;
import android.provider.Settings;
import androidx.graphics.lowlatency.LowLatencyCanvasView;
import java.util.concurrent.ConcurrentLinkedQueue;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicInteger;
import android.os.Build;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import com.onyx.android.sdk.pen.*;
import com.onyx.android.sdk.pen.data.TouchPointList;
import com.onyx.android.sdk.data.note.*;
import java.util.ArrayList;
import java.util.Locale;
import org.json.JSONArray;

// The Onyx renderer handles pen-down feedback. Send only completed strokes to
// Folio, then wait for the WebView to display the permanent ink before rearming.
public final class PenAdapter {
    private final WebView web;
    private TouchHelper helper;
    private Front front;
    private volatile String mode="Off";
    private final AtomicInteger downs=new AtomicInteger(), ups=new AtomicInteger(),
        cancels=new AtomicInteger(), rawStarts=new AtomicInteger(), missed=new AtomicInteger();

    @JavascriptInterface public void resetStats() {
        downs.set(0); ups.set(0); cancels.set(0); rawStarts.set(0); missed.set(0);
    }
    @JavascriptInterface public String stats() {
        return mode+" / Base width "+(Math.round(previewWidth*10)/10f)+" px / Stylus down "+downs.get()
            +" / up "+ups.get()+" / canceled "+cancels.get()+" / outside "+missed.get()
            +" / Onyx starts "+rawStarts.get();
    }
    private volatile int session;
    private volatile float previewWidth;
    private double pixelRatio;

    // Match the canvas width before pressure. Never clamp the Android path to
    // the vendor renderer range. Preview snapshots this value at ACTION_DOWN.
    @JavascriptInterface public void setWidth(int id,double cssWidth) {
        if(!Double.isFinite(cssWidth) || cssWidth<=0)return;
        web.post(()->{
            if(id!=session || helper==null)return;
            previewWidth=(float)(cssWidth*pixelRatio);
            try { helper.setStrokeWidth(sdkWidth()); }
            catch(RuntimeException | LinkageError ignored) { /* Keep Android input available. */ }
        });
    }
    private float sdkWidth(){return Math.max(1f,Math.min(128f,previewWidth));}

    private volatile int generation;
    private final Runnable timeout = () -> fail();

    private static String compatibility;
    // The SDM driver resolves static methods here. View is the host argument.
    private static final String DISPLAY_HELPER="android.onyx.ViewUpdateHelper";
    // SDMDevice caches its method lookups. Configure the BOOX process before
    // initializing any Onyx object. Never request a class-wide exemption.
    private static synchronized void prepareDisplay(){
        if(compatibility!=null)return;
        String[] methods={
            "getEpdToViewMatrix","mapToRawTouchPoint","mapFromRawTouchPoint",
            "mapToView","mapToEpd","getTouchWidth","getTouchHeight",
            "getMaxTouchPressure","getEpdWidth","getEpdHeight",
            "setStrokeColor","setStrokeWidth","setStrokeStyle","setPainterStyle",
            "getStrokeParameters","setStrokeParameters","setBrushRawDrawingEnabled",
            "setEraserRawDrawingEnabled","setScreenHandWritingPenState",
            "setScreenHandWritingRegionLimit","setScreenHandWritingRegionMode",
            "setScreenHandWritingRegionExclude","getPenState","isValidPenState",
            "startStroke","addStrokePoint","finishStroke","penUp","moveTo","lineTo",
            "quadTo","handwritingRepaint","postInvalidateWithUpdateMode",
            "invalidateWithUpdateMode","refreshScreen","byPass"
        };
        String[] signatures=new String[methods.length];
        for(int i=0;i<methods.length;i++){
            String name=methods[i];
            boolean viewUpdate=name.equals("postInvalidateWithUpdateMode")||
                name.equals("invalidateWithUpdateMode")||name.equals("refreshScreen");
            String owner=viewUpdate?"android/view/View":DISPLAY_HELPER.replace('.','/');
            signatures[i]="L"+owner+";->"+name+"(";
        }
        try{
            boolean accepted=org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions(signatures);
            compatibility=accepted?"Request accepted":"Request declined";
        }catch(RuntimeException|LinkageError e){compatibility=e.getClass().getSimpleName();}
    }
    PenAdapter(WebView web) {
        this.web = web;
        String brand = (Build.MANUFACTURER + " " + Build.BRAND + " " + Build.MODEL).toLowerCase(Locale.ROOT);
        if (brand.contains("onyx") || brand.contains("boox"))
        {
            prepareDisplay();
            try{com.onyx.android.sdk.rx.RxManager.Builder.initAppContext(web.getContext().getApplicationContext());}
            catch(RuntimeException|LinkageError ignored){}
            web.addJavascriptInterface(this, "BooxInk");
        }
    }


    private int previewColor=Color.BLACK;
    @JavascriptInterface public void setInkColor(String hex){
        if(hex==null||!hex.matches("#[0-9A-Fa-f]{6}"))return;
        web.post(()->{
            previewColor=Color.parseColor(hex);
            if(helper!=null)try{helper.setStrokeColor(previewColor);}
            catch(RuntimeException|LinkageError ignored){}
            if(direct!=null)direct.configure();
        });
    }

    // The SDK paints only a transient preview. WebView remains the sole stroke owner.
    private volatile Rapid rapid;
    private volatile Direct direct;
    private WindowManager overlayManager;
    @JavascriptInterface public boolean overlayAllowed(){
        return Settings.canDrawOverlays(web.getContext());
    }
    @JavascriptInterface public void overlaySettings(){
        web.post(()->{
            android.content.Context ctx=web.getContext();
            try{
                ctx.startActivity(new android.content.Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:"+ctx.getPackageName())));
            }catch(RuntimeException e){rapidState="Open Android overlay settings manually";}
        });
    }
    private final android.view.ViewTreeObserver.OnWindowFocusChangeListener focusListener=focused->{
        if(!focused)stopRapid();
    };
    // A normal View passes local stylus coordinates to both SDK renderers.
    // Only the WebView commits geometry, so callbacks cannot duplicate strokes.
    private class Direct extends View {
        final Rect box;
        final ArrayList<Rect> excluded=new ArrayList<>();
        boolean accepts(float x,float y){
            if(!box.contains((int)x,(int)y))return false;
            for(int i=0;i<excluded.size();i++)if(excluded.get(i).contains((int)x,(int)y))return false;
            return true;
        }
        TouchHelper sdk;
        float width;
        int delay;
        Direct(Rect area,float px,int ms){
            super(web.getContext());box=area;width=px;delay=ms;
        }
        @Override protected void onSizeChanged(int w,int h,int ow,int oh){
            super.onSizeChanged(w,h,ow,oh);
            if(w>0&&h>0&&direct==this)configure();
        }
        void configure(){
            if(direct!=this||getWidth()<1||getHeight()<1)return;
            try{
                createReader();
                setupReader(new Rect(0,0,getWidth(),getHeight()));
            }catch(RuntimeException|LinkageError e){fallback(e);}
        }
        void createReader(){
                if(sdk==null)sdk=TouchHelper.create(this,TouchHelper.FEATURE_ALL_TOUCH_RENDER,new RawInputCallback(){
                    @Override public void onPenActive(TouchPoint p){if(direct==Direct.this)counts.activity.incrementAndGet();}
                    @Override public void onBeginRawDrawing(boolean b,TouchPoint p){if(direct==Direct.this)counts.starts.incrementAndGet();}
                    @Override public void onEndRawDrawing(boolean b,TouchPoint p){}
                    @Override public void onRawDrawingTouchPointMoveReceived(TouchPoint p){}
                    @Override public void onRawDrawingTouchPointListReceived(TouchPointList l){}
                    @Override public void onBeginRawErasing(boolean b,TouchPoint p){}
                    @Override public void onEndRawErasing(boolean b,TouchPoint p){}
                    @Override public void onRawErasingTouchPointMoveReceived(TouchPoint p){}
                    @Override public void onRawErasingTouchPointListReceived(TouchPointList l){}
                    @Override public void onPenUpRefresh(android.graphics.RectF region){
                        if(direct!=Direct.this)return;
                        counts.refreshes.incrementAndGet();
                        web.post(()->{if(direct==Direct.this)web.invalidate(box);});
                    }
                },false);
        }
        void setupReader(Rect limit){
                sdk.setStrokeWidth(width);
                sdk.enableFingerTouch(false);
                sdk.onlyEnableFingerTouch(false);
                sdk.setStrokeColor(previewColor);
                sdk.setLimitRect(limit,new ArrayList<Rect>(excluded));
                sdk.openRawDrawing();
                sdk.setStrokeStyle(this instanceof NativeCanvas && ((NativeCanvas)this).sensitivity>0 ? TouchHelper.STROKE_STYLE_FOUNTAIN : TouchHelper.STROKE_STYLE_PENCIL);
                sdk.setStrokeWidth(width);
                sdk.setStrokeColor(previewColor);
                sdk.setPenUpRefreshTimeMs(delay);
                sdk.setRawDrawingRenderEnabled(false);
                counts.requests.incrementAndGet();
                sdk.setRawDrawingEnabled(true);
                if(direct==this)rapidState=(this instanceof NativeCanvas?"Native canvas":"Direct")+" / input "+sdk.isRawDrawingInputEnabled()+" / "+Math.round(width)+" px";
        }
        void fallback(Throwable e){rapidState="Android fallback: "+e.getClass().getSimpleName();release();}
        void release(){
            TouchHelper old=sdk;sdk=null;
            if(old==null)return;
            try{old.setRawDrawingEnabled(false);}catch(RuntimeException|LinkageError ignored){}
            try{old.closeRawDrawing();}catch(RuntimeException|LinkageError ignored){}
        }
        @Override public boolean onTouchEvent(MotionEvent event){
            if(event.getActionMasked()==MotionEvent.ACTION_DOWN){
                if(event.getToolType(0)!=MotionEvent.TOOL_TYPE_STYLUS)return false;
                counts.downs.incrementAndGet();
                requestUnbufferedDispatch(event);
            }
            MotionEvent copy=MotionEvent.obtain(event);
            try{copy.offsetLocation(box.left,box.top);web.dispatchTouchEvent(copy);}
            finally{copy.recycle();}
            return true;
        }
    }
    private static final java.util.concurrent.ExecutorService readerThread=
        java.util.concurrent.Executors.newSingleThreadExecutor();

    // One geometry source per stroke. Never forward framework events to the SDK.
    private final class NativeCanvas extends Direct {
        final int doc,plane;
        volatile boolean rawDown;
        volatile boolean androidStroke;
        @Override void createReader(){
            android.graphics.RectF raw=EpdController.mapToRawTouchPoint(this,new android.graphics.RectF(box));
            android.graphics.Matrix matrix=EpdController.getRawTouchPointToScreenMatrix();
            if(raw==null||!(raw.width()>0&&raw.height()>0)||matrix==null||!matrix.invert(new android.graphics.Matrix()))
                throw new IllegalStateException("Invalid BOOX mapping");
            sdk=TouchHelper.create(this,TouchHelper.FEATURE_ALL_TOUCH_RENDER,new RawInputCallback(){
                Line line;
                boolean current(){return direct==NativeCanvas.this&&!closed;}
                void sample(TouchPoint p){
                    if(p==null||line==null)return;
                    float x=(float)p.getX(),y=(float)p.getY();
                    if(!accepts(x,y)){line.stopped=true;return;}
                    line.add(x,y,Math.max(0,Math.min(1,(float)p.getPressure()/4095f)));
                }
                @Override public void onPenActive(TouchPoint p){if(current())counts.activity.incrementAndGet();}
                @Override public synchronized void onBeginRawDrawing(boolean b,TouchPoint p){
                    if(!current()||!ready||androidStroke||p==null||!accepts((float)p.getX(),(float)p.getY()))return;
                    rawDown=true;removeCallbacks(idle);counts.starts.incrementAndGet();line=new Line();sample(p);
                }
                @Override public synchronized void onRawDrawingTouchPointMoveReceived(TouchPoint p){if(current())sample(p);}
                @Override public synchronized void onEndRawDrawing(boolean b,TouchPoint p){
                    if(line==null)return;
                    sample(p);Line done=line;line=null;rawDown=false;
                    if(!current()||done.segments.isEmpty())return;
                    counts.ends.incrementAndGet();
                    web.post(()->{
                        done.commit();
                        if(current()){removeCallbacks(idle);postDelayed(idle,delay);}
                    });
                }
                @Override public void onRawDrawingTouchPointListReceived(TouchPointList l){}
                @Override public void onBeginRawErasing(boolean b,TouchPoint p){}
                @Override public void onEndRawErasing(boolean b,TouchPoint p){}
                @Override public void onRawErasingTouchPointMoveReceived(TouchPoint p){}
                @Override public void onRawErasingTouchPointListReceived(TouchPointList l){}
                @Override public void onPenUpRefresh(android.graphics.RectF r){
                    if(current()){counts.refreshes.incrementAndGet();removeCallbacks(idle);postDelayed(idle,delay);}
                }
            },false);
        }
        final float sensitivity,floor;
        volatile boolean ready,closed;
        boolean opening,wasSplit;
        boolean incremental;
        Front buffer;
        void attachBuffer(ViewGroup parent){
            if(Build.VERSION.SDK_INT>=33&&web.isHardwareAccelerated()){
                try{
                    buffer=new Front(parent);
                    buffer.clip=new Rect(box);
                }catch(RuntimeException|LinkageError ignored){buffer=null;}
            }
            rapidState=buffer==null?"Canvas fallback":"Front buffer";
            try{
                EpdController.setViewDefaultUpdateMode(buffer==null?this:buffer.layer,UpdateMode.GU_FAST);
                rapidState+=" / GU_FAST requested";
            }catch(RuntimeException|LinkageError ignored){rapidState+=" / default refresh";}
        }
        void retire(){
            if(buffer==null){invalidate();return;}
            if(live==null&&pending.isEmpty())buffer.clear();
        }
        void renderNew(){
            if(buffer==null||live==null||live.sent==live.segments.size())return;
            while(live.sent<live.segments.size())buffer.queue.add(live.segments.get(live.sent++));
            buffer.layer.renderFrontBufferedLayer();
        }
        final Paint paint=penPaint();
        final ArrayList<Line> pending=new ArrayList<>();
        Line live;
        final Runnable idle=()->{
            if(direct!=this||live!=null||rawDown)return;
            try{
                com.onyx.android.sdk.api.device.epd.EpdController.invalidate(this,
                    com.onyx.android.sdk.api.device.epd.UpdateMode.GU);
            }catch(RuntimeException|LinkageError ignored){invalidate();}
        };
        NativeCanvas(Rect box,float width,int delay,int doc,int plane,double strength,double minimum){
            super(box,width,delay);
            this.doc=doc;this.plane=plane;sensitivity=(float)strength;floor=(float)minimum;
        }
        @Override void configure(){
            if(incremental||closed||direct!=this||getWidth()<1||getHeight()<1)return;
            try{
                if(ready){if(rawDown)return;sdk.setStrokeWidth(width);sdk.setStrokeColor(previewColor);sdk.setPenUpRefreshTimeMs(delay);return;}
                if(opening)return;
                opening=true;
                createReader();
                readerThread.execute(()->{
                    if(closed||direct!=this)return;
                    try{
                        setupReader(new Rect(box));
                        if(!sdk.isRawDrawingInputEnabled()||!sdk.isRawDrawingRenderEnabled())
                            throw new IllegalStateException("Onyx renderer unavailable");
                        if(direct==this)rapidState="Onyx raw / "+(sensitivity>0?"Fountain":"Pencil")+" / "+Math.round(width)+" px";
                        post(()->{if(!closed&&direct==this){ready=true;configure();}});
                    }catch(RuntimeException|LinkageError e){web.post(()->{if(direct==this)fallback(e);});}
                });
            }catch(RuntimeException|LinkageError e){fallback(e);}
        }
        @Override void release(){
            removeCallbacks(idle);
            if(closed)return;
            closed=true;ready=false;
            if(incremental){
                try{EpdController.resetViewUpdateMode(buffer==null?this:buffer.layer);}
                catch(RuntimeException|LinkageError ignored){}
                if(buffer!=null){buffer.detach();buffer=null;}
                return;
            }
            readerThread.execute(()->{
                super.release();
                web.post(()->{
                    if(direct!=null||!web.isAttachedToWindow())return;
                    try{EpdController.invalidate(web,UpdateMode.GU);}
                    catch(RuntimeException|LinkageError ignored){web.invalidate();}
                });
            });
        }
        final class Line {
            final RapidCounts stats=counts;
            final int before=stats.starts.get(),color=previewColor;
            final float base=width;
            final ArrayList<Segment> segments=new ArrayList<>();
            int sent;
            float x,y,f=1;
            boolean stopped;
            void add(float a,float b,float p){
                if(stopped)return;
                if(!accepts(a,b)){stopped=true;return;}
                a=Math.max(box.left,Math.min(box.right-1,a));
                b=Math.max(box.top,Math.min(box.bottom-1,b));
                if(!Float.isFinite(a)||!Float.isFinite(b))return;
                boolean first=segments.isEmpty();
                if(!first&&x==a&&y==b)return;
                if(!Float.isFinite(p))p=0;
                float next=p>0&&p<=1?Math.max(floor,1+sensitivity*(1.8f*p-.9f)):f;
                f=!first&&next<f?.86f*f+.14f*next:next;
                segments.add(new Segment(first?a:x,first?b:y,a,b,base*f,color));
                x=a;y=b;
                pressures.add(p);
            }
            final ArrayList<Float> pressures=new ArrayList<>();
            void commit(){
                StringBuilder samples=new StringBuilder("[");
                for(int i=0;i<segments.size();i++){
                    Segment seg=segments.get(i);
                    if(i>0)samples.append(',');
                    samples.append('[').append(seg.x2).append(',').append(seg.y2)
                        .append(',').append(pressures.get(i)).append(']');
                }
                pending.add(this);
                web.evaluateJavascript("nativeStroke("+doc+","+plane+","+samples.append(']')+")",result->{
                    if("true".equals(result))stats.commits.incrementAndGet();
                    else stats.rejected.incrementAndGet();
                    web.postVisualStateCallback(0,new WebView.VisualStateCallback(){
                        @Override public void onComplete(long id){pending.remove(Line.this);if(!closed||direct==NativeCanvas.this)retire();}
                    });
                });
            }
        }
        @Override protected void onDraw(Canvas c){
            if(buffer!=null||ready)return;
            c.clipRect(box);
            for(Line line:pending)for(Segment s:line.segments)s.draw(c,paint);
            if(live!=null&&(!ready||live.stats.starts.get()==live.before))
                for(Segment s:live.segments)s.draw(c,paint);
        }
        @Override public boolean onTouchEvent(MotionEvent e){
            int action=e.getActionMasked();
            if(action==MotionEvent.ACTION_DOWN){
                if(e.getPointerCount()==0)return false;
                if(e.getToolType(0)==MotionEvent.TOOL_TYPE_FINGER&&ready&&!rawDown&&box.contains((int)e.getX(),(int)e.getY())){
                    removeCallbacks(idle);
                    idle.run();
                    web.invalidate();
                    return false; // Give the original gesture to WebView.
                }
                if(e.getToolType(0)!=MotionEvent.TOOL_TYPE_STYLUS||!accepts(e.getX(),e.getY()))return false;
                removeCallbacks(idle);
                counts.downs.incrementAndGet();
                if(ready)return true;
                androidStroke=true;live=new Line();
                requestUnbufferedDispatch(e);
            }
            if(live==null)return true;
            if(action==MotionEvent.ACTION_DOWN||action==MotionEvent.ACTION_MOVE||action==MotionEvent.ACTION_UP){
                for(int i=0;i<e.getHistorySize();i++)live.add(e.getHistoricalX(i),e.getHistoricalY(i),e.getHistoricalPressure(i));
                live.add(e.getX(),e.getY(),e.getPressure());
                renderNew();
            }
            if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){
                Line done=live;live=null;androidStroke=false;
                if(action==MotionEvent.ACTION_UP&&!done.segments.isEmpty())done.commit();
                if(action==MotionEvent.ACTION_CANCEL&&buffer!=null){
                    buffer.clear();
                    for(Line line:pending)buffer.queue.addAll(line.segments);
                    if(!pending.isEmpty())buffer.layer.renderFrontBufferedLayer();
                }
                postDelayed(idle,delay);
            }
            if(buffer==null&&(live==null||!ready||live.stats.starts.get()==live.before))invalidate();
            return true;
        }
    }
    private volatile String rapidState="Off";
    private static final class RapidCounts {
        final AtomicInteger commits=new AtomicInteger(),rejected=new AtomicInteger(),activity=new AtomicInteger(),requests=new AtomicInteger(),
            starts=new AtomicInteger(),ends=new AtomicInteger(),refreshes=new AtomicInteger(),downs=new AtomicInteger();
    }
    private volatile RapidCounts counts=new RapidCounts();
    @JavascriptInterface public void resetRapidStats(){counts=new RapidCounts();}
    @JavascriptInterface public String rapidStats(){
        RapidCounts c=counts;
        return rapidState+" / Pen active "+c.activity+" / Enable requests "+c.requests+
            " / Raw starts "+c.starts+" / Raw ends "+c.ends+" / SDK refresh "+c.refreshes+" / Android downs "+c.downs+" / Native commits "+c.commits+" / Rejected "+c.rejected;
    }
    @JavascriptInterface public void rapidBounds(int l,int t,int r,int b,double width,int delay,boolean overlay,boolean nativeInk,boolean incremental,int doc,int plane,double strength,double minimum,String controls){
        web.post(()->{
            Rect box=new Rect(l,t,r,b);
            ArrayList<Rect> holes=new ArrayList<>();
            try{
                org.json.JSONArray list=new org.json.JSONArray(controls);
                for(int i=0;i<list.length();i++){
                    org.json.JSONArray xy=list.getJSONArray(i);
                    Rect hole=new Rect(xy.getInt(0),xy.getInt(1),xy.getInt(2),xy.getInt(3));
                    if(hole.intersect(box))holes.add(hole);
                }
            }catch(org.json.JSONException e){stopRapid();return;}
            if(l>=r||t>=b||helper!=null||!web.isShown()||!web.hasWindowFocus()||
               !(web.getParent() instanceof android.widget.FrameLayout)||
               !box.intersect(0,0,web.getWidth(),web.getHeight())||!Double.isFinite(width)){
                stopRapid();return;
            }
            float px=(float)Math.max(1,Math.min(128,width));
            int ms=Math.max(100,Math.min(3000,delay));
            if(!overlay&&direct!=null&&direct.box.equals(box)&&nativeInk==(direct instanceof NativeCanvas)){
                if(nativeInk){
                    NativeCanvas view=(NativeCanvas)direct;
                    if(!view.excluded.equals(holes)||view.incremental!=incremental||view.doc!=doc||view.plane!=plane||view.sensitivity!=(float)strength||view.floor!=(float)minimum)stopRapid();
                }
            }
            if(!overlay&&direct!=null&&direct.box.equals(box)&&nativeInk==(direct instanceof NativeCanvas)){
                direct.width=px;direct.delay=ms;direct.configure();return;
            }
            if(overlay&&rapid!=null&&rapid.box.equals(box)){
                rapid.delay=ms;rapid.style();return;
            }
            stopRapid();
            rapidState="Waiting for surface";
            web.getViewTreeObserver().addOnWindowFocusChangeListener(focusListener);
            if(!overlay){
                if(nativeInk){
                    direct=new NativeCanvas(box,px,ms,doc,plane,strength,minimum);
                    direct.excluded.addAll(holes);
                    ViewGroup parent=(ViewGroup)web.getParent();
                    ((NativeCanvas)direct).wasSplit=parent.isMotionEventSplittingEnabled();
                    parent.setMotionEventSplittingEnabled(false);
                    ((NativeCanvas)direct).incremental=incremental;
                    if(incremental)((NativeCanvas)direct).attachBuffer(parent);
                    parent.addView(direct,new android.widget.FrameLayout.LayoutParams(-1,-1));
                    return;
                }
                direct=new Direct(box,px,ms);
                android.widget.FrameLayout.LayoutParams lp=new android.widget.FrameLayout.LayoutParams(box.width(),box.height());
                lp.gravity=android.view.Gravity.LEFT|android.view.Gravity.TOP;
                lp.leftMargin=box.left;lp.topMargin=box.top;
                ((ViewGroup)web.getParent()).addView(direct,lp);
                return;
            }
            if(!overlayAllowed()){stopRapid();rapidState="Overlay permission required";return;}
            try{
                overlayManager=web.getContext().getSystemService(WindowManager.class);
                rapid=new Rapid(box,3f,ms);
                WindowManager.LayoutParams lp=new WindowManager.LayoutParams(box.width(),box.height(),
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE|WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
                lp.gravity=android.view.Gravity.LEFT|android.view.Gravity.TOP;
                int[] loc=new int[2];web.getLocationOnScreen(loc);
                Rect visible=new Rect();web.getWindowVisibleDisplayFrame(visible);
                lp.x=loc[0]+box.left-visible.left;lp.y=loc[1]+box.top-visible.top;
                overlayManager.addView(rapid,lp);
            }catch(RuntimeException|LinkageError e){stopRapid();rapidState="Android fallback: "+e.getClass().getSimpleName();}
        });
    }
    private void stopRapid(){
        if(web.getViewTreeObserver().isAlive())web.getViewTreeObserver().removeOnWindowFocusChangeListener(focusListener);
        Direct d=direct;direct=null;
        if(d!=null){
            if(d instanceof NativeCanvas&&d.getParent() instanceof ViewGroup)
                ((ViewGroup)d.getParent()).setMotionEventSplittingEnabled(((NativeCanvas)d).wasSplit);
            d.release();
            if(d.getParent() instanceof ViewGroup)((ViewGroup)d.getParent()).removeView(d);
        }
        Rapid old=rapid;rapid=null;
        if(old!=null){
            old.releasePen();
            if(overlayManager!=null)try{overlayManager.removeViewImmediate(old);}catch(IllegalArgumentException ignored){}
        }
        overlayManager=null;
    }
    private final class Rapid extends android.view.SurfaceView implements android.view.SurfaceHolder.Callback{
        final Rect box;
        float width;
        int delay;
        volatile int epoch;
        TouchHelper sdk;
        Rapid(Rect area,float px,int ms){
            super(web.getContext());box=area;width=px;delay=ms;
            setZOrderOnTop(true);getHolder().setFormat(PixelFormat.TRANSPARENT);
            setClickable(false);setFocusable(false);getHolder().addCallback(this);
        }
        @Override public boolean onTouchEvent(MotionEvent e){
            if(e.getActionMasked()==MotionEvent.ACTION_DOWN&&e.getToolType(0)==MotionEvent.TOOL_TYPE_STYLUS)
                counts.downs.incrementAndGet();
            return false;
        }
        void releasePen(){
            epoch++;
            TouchHelper old=sdk;sdk=null;
            if(old!=null){
                try{old.setRawDrawingEnabled(false);}catch(RuntimeException|LinkageError ignored){}
                try{old.closeRawDrawing();}catch(RuntimeException|LinkageError ignored){}
            }
        }
        void error(Throwable ex){
            rapidState="Android fallback: "+ex.getClass().getSimpleName();releasePen();
        }
        void style(){
            if(sdk==null)return;
            try{
                sdk.setPenUpRefreshTimeMs(delay);
                sdk.setStrokeColor(Color.BLACK);
                sdk.setStrokeWidth(width);
            }catch(RuntimeException|LinkageError ex){error(ex);}
        }
        @Override public void surfaceCreated(android.view.SurfaceHolder h){}
        @Override public void surfaceDestroyed(android.view.SurfaceHolder h){releasePen();}
        @Override public void surfaceChanged(android.view.SurfaceHolder h,int fmt,int w,int height){
            if(rapid!=this||w<=0||height<=0)return;
            releasePen();
            final int id=epoch;
            try{
                Canvas blank=h.lockCanvas();
                if(blank!=null)try{blank.drawColor(Color.TRANSPARENT,android.graphics.PorterDuff.Mode.CLEAR);}
                finally{h.unlockCanvasAndPost(blank);}
                sdk=TouchHelper.create(this,TouchHelper.FEATURE_SF_TOUCH_RENDER,new RawInputCallback(){
                    // Each surface generation owns its gate. Filter repeated activity
                    // before posting to the UI thread, preserving transition order.
                    private boolean requested;
                    synchronized void signal(boolean active){
                        if(rapid!=Rapid.this||epoch!=id)return;
                        RapidCounts c=counts;
                        if(active)c.activity.incrementAndGet();
                        else c.refreshes.incrementAndGet();
                        if(requested==active)return;
                        requested=active;
                        web.post(()->{
                            if(rapid!=Rapid.this||epoch!=id||sdk==null)return;
                            try{
                                if(active){
                                    c.requests.incrementAndGet();
                                    // Reader stays open. Avoid the combined call that resets defaults.
                                    sdk.setRawDrawingEnabled(true);
                                    style();
                                }else{
                                    sdk.setRawDrawingRenderEnabled(false);
                                    web.invalidate(box);
                                }
                            }catch(RuntimeException|LinkageError ex){error(ex);}
                        });
                    }
                    @Override public void onPenActive(TouchPoint p){signal(true);}
                    @Override public void onPenUpRefresh(android.graphics.RectF r){signal(false);}
                    @Override public void onBeginRawDrawing(boolean b,TouchPoint p){
                        if(rapid==Rapid.this&&epoch==id)counts.starts.incrementAndGet();
                    }
                    @Override public void onEndRawDrawing(boolean b,TouchPoint p){}
                    @Override public void onRawDrawingTouchPointMoveReceived(TouchPoint p){}
                    @Override public void onRawDrawingTouchPointListReceived(TouchPointList p){}
                    @Override public void onBeginRawErasing(boolean b,TouchPoint p){}
                    @Override public void onEndRawErasing(boolean b,TouchPoint p){}
                    @Override public void onRawErasingTouchPointMoveReceived(TouchPoint p){}
                    @Override public void onRawErasingTouchPointListReceived(TouchPointList p){}
                });
                sdk.setPenUpRefreshTimeMs(delay);
                sdk.setStrokeColor(Color.BLACK);
                sdk.setStrokeStyle(TouchHelper.STROKE_STYLE_PENCIL);
                sdk.openRawDrawing();
                sdk.setStrokeWidth(width);
                sdk.setLimitRect(new Rect(0,0,w,height),new ArrayList<Rect>());
                if(!sdk.isRawDrawingInputEnabled())sdk.setRawInputReaderEnable(true);
                rapidState=sdk.isRawDrawingInputEnabled()?"Reader enabled":"Reader off";
                style();
            }catch(RuntimeException|LinkageError ex){error(ex);}
        }
    }

    boolean inUse() { return helper != null; }

    @JavascriptInterface public void stop() { web.post(this::close); }

    @JavascriptInterface public void start(int id, double x, double y, double w,
                                            double h, double viewport, double width,
                                            double sensitivity, double floor, boolean lowLatency) {
        web.post(() -> {
            close();
            session = id;
            if (!web.isShown() || !web.hasWindowFocus() || viewport <= 0) { fail(); return; }
            double scale = web.getWidth()/viewport;
            pixelRatio=scale;
            previewWidth=(float)(width*scale);
            Rect rect = new Rect((int)Math.ceil(x*scale),(int)Math.ceil(y*scale),
                (int)Math.floor((x+w)*scale),(int)Math.floor((y+h)*scale));
            if (!rect.intersect(0,0,web.getWidth(),web.getHeight())) { fail(); return; }
            try {
                int token = generation;
                Input input = new Input(token,rect,scale,sensitivity,floor);
                helper = TouchHelper.create(web,TouchHelper.FEATURE_SF_TOUCH_RENDER,input);
                helper.setLimitRect(rect,new ArrayList<Rect>());
                helper.openRawDrawing();
                helper.setStrokeStyle(TouchHelper.STROKE_STYLE_PENCIL);
                helper.setStrokeWidth(sdkWidth());
                helper.setStrokeColor(previewColor);
                helper.setRawDrawingEnabled(true);
                if (!helper.isRawDrawingCreated() || !helper.isRawDrawingRenderEnabled()
                        || !helper.isRawDrawingInputEnabled()) { fail(); return; }
                mode="Overlay";
                if(lowLatency && Build.VERSION.SDK_INT>=33 && web.isHardwareAccelerated()
                        && web.getParent() instanceof ViewGroup) {
                    try {
                        front=new Front((ViewGroup)web.getParent());
                        mode="Front buffer";
                    } catch(RuntimeException | LinkageError ignored) {front=null;}
                }
                web.setOnTouchListener((v,event) -> input.motion(event,previewWidth));
                web.evaluateJavascript("booxReady("+session+")",null);
            } catch (RuntimeException | LinkageError ex) { fail(); }
        });
    }
    void close() {
        stopRapid();
        generation++;
        web.setOnTouchListener(null);
        for (Preview preview:previews) web.getOverlay().remove(preview);
        previews.clear();
        if(front!=null){front.detach();front=null;}
        web.removeCallbacks(timeout);
        TouchHelper old=helper;
        helper=null;
        if (old!=null) {
            try { old.setRawDrawingEnabled(false); } catch (RuntimeException | LinkageError ignored) {}
            try { old.closeRawDrawing(); } catch (RuntimeException | LinkageError ignored) {}
        }
        web.invalidate();
    }
    void fail() {
        int id=session;
        close();
        web.evaluateJavascript("booxFailed("+id+")",null);
    }
    private void commit(int token, String samples) {
        if (token!=generation || helper==null) return;
        try {
            helper.setRawDrawingEnabled(false);
            web.removeCallbacks(timeout);
            web.postDelayed(timeout,2500);
            web.evaluateJavascript("onBooxStroke("+session+","+samples+")",result -> {
                if (token!=generation) return;
                if (!"true".equals(result)) { fail(); return; }
                web.invalidate();
                web.postVisualStateCallback(token,new WebView.VisualStateCallback(){
                    @Override public void onComplete(long ignored) {
                        if (token!=generation || helper==null) return;
                        web.removeCallbacks(timeout);
                        web.postOnAnimation(() -> {
                            if (token!=generation || helper==null) return;
                            try { helper.setRawDrawingEnabled(true); }
                            catch (RuntimeException | LinkageError ex) { fail(); }
                        });
                    }
                });
            });
        } catch (RuntimeException | LinkageError ex) { fail(); }
    }

    // Immutable segments cross from the UI thread to AndroidX's drawing thread.
    private static final class Segment {
        final float x,y,x2,y2,width;
        final int color;
        Segment(float x,float y,float x2,float y2,float width,int color){
            this.color=color;
            this.x=x;this.y=y;this.x2=x2;this.y2=y2;this.width=width;
        }
        void draw(Canvas c,Paint p){
            p.setColor(color);p.setStrokeWidth(width);
            if(x==x2 && y==y2)c.drawPoint(x,y,p);
            else c.drawLine(x,y,x2,y2,p);
        }
    }
    private static Paint penPaint(){
        Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.BLACK);
        paint.setStrokeCap(Paint.Cap.ROUND);
        return paint;
    }
    private static final class Front implements LowLatencyCanvasView.Callback {
        final ViewGroup parent;
        final LowLatencyCanvasView layer;
        final ConcurrentLinkedQueue<Segment> queue=new ConcurrentLinkedQueue<>();
        final Paint paint=penPaint();
        volatile Rect clip;
        Front(ViewGroup parent){
            this.parent=parent;
            layer=new LowLatencyCanvasView(parent.getContext());
            layer.setClickable(false);
            layer.setFocusable(false);
            layer.setRenderCallback(this);
            parent.addView(layer,new ViewGroup.LayoutParams(-1,-1));
        }
        @Override public void onDrawFrontBufferedLayer(Canvas c,int w,int h){
            int save=c.save();
            if(clip!=null)c.clipRect(clip);
            Segment segment;
            while((segment=queue.poll())!=null)segment.draw(c,paint);
            c.restoreToCount(save);
        }
        @Override public void onRedrawRequested(Canvas c,int w,int h){
            // Permanent strokes are already in the WebView underneath.
        }
        void clear(){queue.clear();layer.clear();}
        void detach(){queue.clear();parent.removeView(layer);}
    }
    private final ArrayList<Preview> previews=new ArrayList<>();
    private final class Preview extends Drawable {
        final Paint paint=penPaint();
        final ArrayList<Segment> segments=new ArrayList<>();
        final JSONArray samples=new JSONArray();
        final int pointer;
        final float base;
        final int color=previewColor;
        float x,y,factor=1;
        int sent;
        final long down=SystemClock.uptimeMillis();
        boolean visible;
        Preview(int pointer,float width) {
            this.pointer=pointer;base=width;
            setBounds(0,0,web.getWidth(),web.getHeight());
        }
        void show() {
            if(!visible){
                previews.add(this);
                if(front==null)web.getOverlay().add(this);
                visible=true;
            }
            if(front==null){invalidateSelf();return;}
            if(sent==segments.size())return;
            while(sent<segments.size())front.queue.add(segments.get(sent++));
            front.layer.renderFrontBufferedLayer();
        }
        void finish(){
            if(!previews.remove(this))return;
            if(front==null)web.getOverlay().remove(this);
            else if(previews.isEmpty())front.clear();
            visible=false;
        }
        @Override public void draw(Canvas canvas){for(Segment s:segments)s.draw(canvas,paint);}
        @Override public void setAlpha(int alpha){paint.setAlpha(alpha);}
        @Override public void setColorFilter(ColorFilter f){paint.setColorFilter(f);}
        @Override public int getOpacity(){return PixelFormat.TRANSLUCENT;}
    }

    private final class Input extends RawInputCallback {
        final int token;
        final Rect rect;
        final double scale,sensitivity,floor;
        JSONArray points;
        Preview preview;
        final AtomicInteger begins=new AtomicInteger();
        volatile long rawDown=-10000;
        volatile boolean rawActive;
        void add(Preview line,float x,float y,float pressure) {
            if(!rect.contains((int)x,(int)y))return;
            boolean first=line.samples.length()==0;
            if(!first && x==line.x && y==line.y)return;
            pressure=Math.min(1f,pressure);
            float f=pressure>0?(float)Math.max(floor,1+sensitivity*(1.8*pressure-.9)):line.factor;
            if(!first && f<line.factor)f=line.factor*.86f+f*.14f;
            line.factor=f;
            if(first){line.x=x;line.y=y;}
            line.segments.add(new Segment(line.x,line.y,x,y,Math.max((float)(.6*scale),line.base*f),line.color));
            line.x=x;line.y=y;
            try {
                line.samples.put(new JSONArray().put((x-rect.left)/scale)
                    .put((y-rect.top)/scale).put(Math.min(1f,pressure)));
            } catch(org.json.JSONException ignored) {}
        }
        boolean motion(MotionEvent e,float width) {
            if(token!=generation)return false;
            int action=e.getActionMasked();
            if(action==MotionEvent.ACTION_DOWN){
                if(preview!=null){cancels.incrementAndGet();preview.finish();}
                preview=null;
                if(e.getToolType(0)!=MotionEvent.TOOL_TYPE_STYLUS)return false;
                if(!rect.contains((int)e.getX(),(int)e.getY())){missed.incrementAndGet();return false;}
                downs.incrementAndGet();
                preview=new Preview(e.getPointerId(0),width);
                web.requestUnbufferedDispatch(e);
            }
            Preview line=preview;
            if(line==null)return false;
            int i=e.findPointerIndex(line.pointer);
            if(action==MotionEvent.ACTION_CANCEL || i<0){
                cancels.incrementAndGet();line.finish();preview=null;return true;
            }
            for(int j=0;j<e.getHistorySize();j++)
                add(line,e.getHistoricalX(i,j),e.getHistoricalY(i,j),e.getHistoricalPressure(i,j));
            add(line,e.getX(i),e.getY(i),e.getPressure(i));
            // When the raw reader owns this stroke, leave the display to Onyx.
            if((rawActive && Math.abs(rawDown-line.down)<120) || (action==MotionEvent.ACTION_UP && !line.visible))line.finish();
            else line.show();
            if(action==MotionEvent.ACTION_UP ||
               (action==MotionEvent.ACTION_POINTER_UP && e.getActionIndex()==i)){
                preview=null;
                ups.incrementAndGet();
                Runnable send=()->{
                    if(token!=generation || line.samples.length()==0){line.finish();return;}
                    web.evaluateJavascript("onBooxStroke("+session+","+line.samples+
                            ",'android',"+begins.get()+")",result->{
                        if(token!=generation)return;
                        web.postVisualStateCallback(token,new WebView.VisualStateCallback(){
                            @Override public void onComplete(long ignored){line.finish();}
                        });
                    });
                    web.postDelayed(line::finish,1200);
                };
                if(begins.get()>0)web.postDelayed(send,32);else send.run();
            }
            return true;
        }
        Input(int token,Rect rect,double scale,double sensitivity,double floor) {
            this.sensitivity=sensitivity;this.floor=floor;
            this.token=token; this.rect=rect; this.scale=scale;
        }
        void append(TouchPoint p) {
            if (p==null || points==null || generation!=token) return;
            try {
                double x=p.getX(),y=p.getY();
                if (!rect.contains((int)x,(int)y)) return;
                double pressure=p.getPressure();
                if (pressure>1) pressure=Math.min(1,pressure/4096.0);
                points.put(new JSONArray().put((x-rect.left)/scale)
                    .put((y-rect.top)/scale).put(pressure));
            } catch (Exception ex) { web.post(() -> { if(token==generation) fail(); }); }
        }
        @Override public synchronized void onBeginRawDrawing(boolean b, TouchPoint p) {
            if(token!=generation)return;
            begins.incrementAndGet();rawStarts.incrementAndGet();
            rawDown=SystemClock.uptimeMillis();
            rawActive=true;
            points=new JSONArray(); append(p);
        }
        @Override public synchronized void onRawDrawingTouchPointMoveReceived(TouchPoint p) { append(p); }
        @Override public synchronized void onRawDrawingTouchPointListReceived(TouchPointList list) {
            // Some firmware delivers the full batch with few or no move callbacks.
            if (generation!=token || list==null || list.getPoints()==null) return;
            JSONArray live=points;
            points=new JSONArray();
            for (TouchPoint sample:list.getPoints()) append(sample);
            if (live!=null && live.length()>points.length()) points=live;
        }
        @Override public synchronized void onEndRawDrawing(boolean b, TouchPoint p) {
            rawActive=false;
            if (points==null) return;
            append(p);
            if(points.length()>0) {
                String payload=points.toString();
                web.post(() -> commit(token,payload));
            }
            points=null;
        }
        @Override public void onBeginRawErasing(boolean b,TouchPoint p) {
            web.post(() -> {
                if(token!=generation)return;
                close();
                web.evaluateJavascript("leaveBoox();choose('Erase')",null);
            });
        }
        @Override public void onEndRawErasing(boolean b, TouchPoint p) {}
        @Override public void onRawErasingTouchPointMoveReceived(TouchPoint p) {}
        @Override public void onRawErasingTouchPointListReceived(TouchPointList list) {}
    }
}

