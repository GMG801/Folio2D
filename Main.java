package app.folio.flat;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.*;
import android.view.MotionEvent;
import android.widget.Toast;
import java.io.OutputStream;
import static android.Manifest.permission.CAMERA;

public class Main extends Activity implements Runnable {
    WebView browser;
    DrawingSurface surface;
    @JavascriptInterface public void inkBounds(int left,int top,int right,int bottom){
        runOnUiThread(()->{
            if(isDestroyed())return;
            int w=Math.min(browser.getWidth(),right)-left;
            int h=Math.min(browser.getHeight(),bottom)-top;
            if(left<0 || top<0 || w<1 || h<1){
                surface.setVisibility(android.view.View.GONE);
                return;
            }
            android.widget.FrameLayout.LayoutParams lp=new android.widget.FrameLayout.LayoutParams(w,h);
            lp.leftMargin=left;lp.topMargin=top;
            lp.gravity=android.view.Gravity.TOP|android.view.Gravity.LEFT;
            surface.setLayoutParams(lp);
            surface.setVisibility(android.view.View.VISIBLE);
        });
    }
    @JavascriptInterface public void inkFrame(){
        runOnUiThread(()->{
            if(!isDestroyed() && browser.isAttachedToWindow()){
                browser.postInvalidateOnAnimation(surface.getLeft(),surface.getTop(),surface.getRight(),surface.getBottom());
            }
        });
    }
    PenAdapter pen;
    ValueCallback<Uri[]> callback;
    PermissionRequest camera;
    byte[] pending;
    String filename;
    private volatile boolean fastPen;
    @JavascriptInterface public void setFastPen(boolean enable) {
        fastPen = enable;
    }
    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (fastPen && event.getActionMasked() == MotionEvent.ACTION_DOWN
                && event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS && browser != null) {
            browser.requestUnbufferedDispatch(event);
        }
        return super.dispatchTouchEvent(event);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        browser = new WebView(this);
        WebSettings settings = browser.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true);
        browser.setWebChromeClient(new Chrome(this));
        browser.addJavascriptInterface(this, "FolioFiles");
        pen = new PenAdapter(browser);
        android.widget.FrameLayout host=new android.widget.FrameLayout(this);
        host.addView(browser,-1,-1);
        surface=new DrawingSurface(browser);
        surface.setVisibility(android.view.View.GONE);
        host.addView(surface,1,1);
        setContentView(host);
        browser.loadUrl("file:///android_asset/Folio.html");
    }
    @Override public void onPause() {
        if (pen != null) pen.close();
        browser.onPause();
        super.onPause();
    }
    @Override public void onDestroy() {
        if (pen != null) pen.close();
        super.onDestroy();
    }
    @Override public void onBackPressed() {
        if (pen != null && pen.inUse()) {
            pen.close();
            browser.evaluateJavascript("leaveBoox()",null);
        } else super.onBackPressed();
    }
    @Override public void onResume() {
        super.onResume();
        browser.onResume();
    }
    @JavascriptInterface public void exportFile(String name, String data) {
        pending = Base64.decode(data, Base64.DEFAULT);
        filename = name;
        runOnUiThread(this);
    }
    @Override public void run() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream")
            .putExtra(Intent.EXTRA_TITLE, filename);
        startActivityForResult(intent, 2);
    }
    @Override public void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request,result,data);
        if (request == 1 && callback != null) {
            callback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result,data));
            callback = null;
        } else if (request == 2) {
            byte[] buffer = pending;
            pending = null;
            if (result != RESULT_OK || data == null || buffer == null) return;
            try (OutputStream stream = getContentResolver().openOutputStream(data.getData())) {
                stream.write(buffer);
            } catch (Exception e) {
                Toast.makeText(this,"Could not save file",Toast.LENGTH_LONG).show();
            }
        }
    }
    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        if (camera == null) return;
        PermissionRequest p = camera;
        camera = null;
        if (checkSelfPermission(CAMERA) == 0) p.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
        else p.deny();
    }
}
class Chrome extends WebChromeClient {
    Main owner;
    Chrome(Main activity) { owner = activity; }
    @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb, FileChooserParams options) {
        owner.callback = cb;
        owner.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),1);
        return true;
    }
    @Override public void onPermissionRequest(PermissionRequest request) {
        if (owner.checkSelfPermission(CAMERA) == 0) {
            request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
        } else {
            owner.camera = request;
            owner.requestPermissions(new String[]{CAMERA},3);
        }
    }
}

// Firmware target. Keep WebView as the single owner of stroke and gesture state.
final class DrawingSurface extends android.view.View {
    private final WebView web;
    DrawingSurface(WebView web){
        super(web.getContext());
        this.web=web;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }
    @Override public boolean onTouchEvent(MotionEvent event){
        if(event.getActionMasked()==MotionEvent.ACTION_DOWN &&
           event.getToolType(0)!=MotionEvent.TOOL_TYPE_STYLUS)return false;
        MotionEvent copy=MotionEvent.obtain(event);
        try{
            copy.offsetLocation(getLeft()-web.getLeft(),getTop()-web.getTop());
            web.dispatchTouchEvent(copy);
            return true;
        }finally{copy.recycle();}
    }
}

