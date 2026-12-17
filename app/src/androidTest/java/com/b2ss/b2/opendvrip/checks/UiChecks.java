package com.b2ss.b2.opendvrip.checks;

import android.app.*;
import android.content.*;
import android.os.*;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.view.*;
import android.widget.*;
import java.lang.reflect.*;
import java.util.*;
import java.time.*;
import java.time.format.*;

/** On-device checks: reports only assertions and geometry, never credentials or pictures. */
public class UiChecks extends Instrumentation {
    private Activity activity;
    private int passed;
    private Object field(Object object, String name) throws Exception {
        Field f = object.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(object);
    }
    private Object call(String name, Class<?>[] types, Object... values) throws Exception {
        Method m = activity.getClass().getDeclaredMethod(name, types); m.setAccessible(true); return m.invoke(activity, values);
    }
    private void ui(Runnable r) { runOnMainSync(r); waitForIdleSync(); }
    private void check(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
    private void note(String message) { Bundle b=new Bundle(); b.putString("progress",message); sendStatus(0,b); }
    private void pass(String message) { passed++; Bundle b = new Bundle(); b.putString("check", message); sendStatus(0,b); }
    private void await(java.util.concurrent.Callable<Boolean> condition, long millis, String failure) throws Exception {
        long deadline=SystemClock.elapsedRealtime()+millis;
        while(SystemClock.elapsedRealtime()<deadline) { if(condition.call()) return; Thread.sleep(250); }
        throw new AssertionError(failure);
    }
    private Button button(View root, String text) {
        if(root instanceof Button && ((Button)root).getText().toString().equals(text)) return (Button)root;
        if(root instanceof ViewGroup) for(int i=0;i<((ViewGroup)root).getChildCount();i++) {
            Button found=button(((ViewGroup)root).getChildAt(i),text); if(found!=null)return found;
        }
        return null;
    }
    private void click(String text) { ui(()-> { Button b=button(activity.getWindow().getDecorView(),text); check(b!=null && b.isEnabled(),"Missing/enabled action: "+text); b.performClick(); }); }
    private boolean connected() throws Exception { return (Boolean)field(activity,"connected"); }
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        if (args == null || !"true".equals(args.getString("recorderChecks"))) {
            Bundle result = new Bundle();
            result.putString("result", "Skipped recorder checks. These read footage and save a clip.");
            finish(Activity.RESULT_CANCELED, result);
            return;
        }
        start();
    }
    @Override public void onStart() {
        Bundle result=new Bundle();
        try {
            Intent launch=new Intent().setClassName("com.b2ss.b2.opendvrip","com.b2ss.b2.opendvrip.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity=startActivitySync(launch); waitForIdleSync();
            ui(()-> {
                try {
                    LinearLayout form=new LinearLayout(activity);
                    EditText secret=(EditText)call("field",new Class[]{LinearLayout.class,String.class,String.class,int.class},form,"Test password","synthetic-secret",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
                    check(secret.getTransformationMethod() instanceof PasswordTransformationMethod,"Saved password is not masked");
                    check(!secret.isSaveEnabled(),"Secret is saved in Activity state");
                    secret.setText("synthetic-pasted-secret"); secret.requestFocus();
                    check(secret.getTransformationMethod() instanceof PasswordTransformationMethod,"Pasted password is not masked");
                    Button reveal=button(form,"Show password"); check(reveal!=null,"Missing reveal action"); reveal.performClick();
                    check(secret.getTransformationMethod()==null,"Reveal does not work");
                    button(form,"Hide password").performClick();
                    check(secret.getTransformationMethod() instanceof PasswordTransformationMethod,"Hide does not work");
                } catch(Exception e) { throw new RuntimeException(e); }
            });
            pass("Actual password widgets: saved/pasted values masked, reveal/hide, Activity state disabled");
            await(()->connected(),25000,"Saved-login auto-connect did not complete");
            int count = (Integer)field(activity,"cameraCount");
            check(count >= 2, "This check needs two camera channels");
            await(()-> {
                List<?> views=(List<?>)field(activity,"videos");
                if(views.size()!=count)return false;
                for(Object binding:views) if((Long)field(field(binding,"view"),"lastRenderedAt")==0)return false;
                return true;
            },25000,"Not all cameras rendered a frame");
            ui(()-> {
                try {
                    for(Object binding:(List<?>)field(activity,"videos")) {
                        View video=(View)field(binding,"view");
                        double aspect=(Double)field(video,"displayAspect");
                        check(video.getWidth()>0 && video.getHeight()>0,"Empty video surface");
                        check(Math.abs(video.getWidth()-video.getHeight()*aspect)<=Math.max(2,aspect+1),"Stretched video surface");
                        check(video.getParent() instanceof FrameLayout,"Video is not in an overlay container");
                        check(((TextView)field(binding,"status")).getText().length()<=1,"Overview has text status rows");
                    }
                } catch(Exception e) { throw new RuntimeException(e); }
            });
            pass("Cold-start auto-connect: rendered camera surfaces, proportional fitting and compact indicators");
            ui(()-> {
                try { ((View)((View)field(((List<?>)field(activity,"videos")).get(0),"view")).getParent()).performClick();
                } catch(Exception e) {throw new RuntimeException(e);}
            });
            await(()->((List<?>)field(activity,"videos")).size()==1 && (Long)field(field(((List<?>)field(activity,"videos")).get(0),"view"),"lastRenderedAt")>0,20000,"Enlarged camera did not render");
            ActivityMonitor monitor=addMonitor("com.b2ss.b2.opendvrip.MainActivity",null,false);
            ui(()->activity.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
            Activity rotated=waitForMonitorWithTimeout(monitor,10000); removeMonitor(monitor);
            check(rotated!=null,"Landscape recreation failed"); activity=rotated;
            await(()->connected() && ((List<?>)field(activity,"videos")).size()==1,20000,"Enlarged camera not retained after rotation");
            click("‹ All cameras");
            monitor=addMonitor("com.b2ss.b2.opendvrip.MainActivity",null,false);
            ui(()->activity.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT));
            rotated=waitForMonitorWithTimeout(monitor,10000); removeMonitor(monitor);
            check(rotated!=null,"Portrait recreation failed"); activity=rotated;
            await(()->connected() && ((List<?>)field(activity,"videos")).size()==count,20000,"Overview not restored after rotation");
            pass("Enlarged live camera renders; landscape preserves selected camera; Back and portrait restore overview");
            click("Recordings");
            Object saved=field(activity,"profile");
            Object api=Class.forName("com.b2ss.b2.opendvrip.RecorderApi").getConstructor(saved.getClass()).newInstance(saved);
            LocalDateTime clock=(LocalDateTime)api.getClass().getMethod("readClock").invoke(api);
            DateTimeFormatter format=DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");
            ui(()-> {
                try {
                    Field from=activity.getClass().getDeclaredField("searchFrom"); from.setAccessible(true);from.set(activity,clock.minusHours(1).format(format));
                    Field to=activity.getClass().getDeclaredField("searchTo");to.setAccessible(true);to.set(activity,clock.format(format));
                    call("changedSearch",new Class[]{});
                } catch(Exception e){throw new RuntimeException(e);}
            });
            click("Find recordings");
            await(()->!(Boolean)field(field(activity,"searchState"),"loading"),20000,"First recording search did not finish");
            Object first=field(field(activity,"searchState"),"results");
            check(first!=null,"First search failed");
            ui(()-> {
                try {
                    ListView list=(ListView)field(activity,"searchList");
                    ViewGroup header=(ViewGroup)list.getChildAt(0);
                    Spinner camera=findSpinner(header); check(camera!=null,"Missing camera selector"); camera.setSelection(1);
                } catch(Exception e) { throw new RuntimeException(e); }
            });
            await(()->(Integer)field(activity,"searchChannel")==1,2000,"Camera selection did not update");
            check(field(field(activity,"searchState"),"results")==null,"Previous camera results remain visible");
            click("Find recordings");
            await(()->!(Boolean)field(field(activity,"searchState"),"loading"),20000,"Second recording search did not finish");
            check(field(field(activity,"searchState"),"results")!=null,"Second search failed");
            click("Find recordings");
            await(()->!(Boolean)field(field(activity,"searchState"),"loading"),20000,"Repeated recording search did not finish");
            pass("Recording search: camera change clears results; second and repeated Find complete");
            List<?> recordings=(List<?>)field(field(activity,"searchState"),"results");
            check(!recordings.isEmpty(),"No recent recorder footage available for playback/export check");
            // Choose a substantial completed segment, avoiding the DVR's transient one-second index entries.
            int recordingIndex=0; long longest=-1;
            for(int i=0;i<recordings.size();i++) {
                Object file=recordings.get(i);
                LocalDateTime begin=(LocalDateTime)file.getClass().getMethod("getStart").invoke(file);
                LocalDateTime end=(LocalDateTime)file.getClass().getMethod("getEnd").invoke(file);
                long duration=Duration.between(begin,end).getSeconds();
                if(duration>longest) {longest=duration;recordingIndex=i;}
            }
            check(longest>=10,"No ten-second recording available for the export check");
            final int selectedIndex=recordingIndex;
            Object recording=recordings.get(selectedIndex);
            LocalDateTime clipStart=(LocalDateTime)recording.getClass().getMethod("getStart").invoke(recording);
            LocalDateTime fileEnd=(LocalDateTime)recording.getClass().getMethod("getEnd").invoke(recording);
            LocalDateTime clipEnd=clipStart.plusSeconds(10).isBefore(fileEnd)?clipStart.plusSeconds(10):fileEnd;
            int channel=(Integer)recording.getClass().getMethod("getChannel").invoke(recording);
            ui(()-> {
                try { ListView list=(ListView)field(activity,"searchList"); int index=list.getHeaderViewsCount()+selectedIndex;
                    list.performItemClick(list.getAdapter().getView(index,null,list),index,index);
                } catch(Exception e){throw new RuntimeException(e);}
            });
            await(()->((List<?>)field(activity,"videos")).size()==1 && (Long)field(field(((List<?>)field(activity,"videos")).get(0),"view"),"lastRenderedAt")>0,25000,"Recorder playback did not render");
            pass("Recorder playback renders a video frame");
            note("Opening short-clip export panel");
            ui(()-> {
                try {call("showClip",new Class[]{int.class,LocalDateTime.class,LocalDateTime.class},channel,clipStart,clipEnd);
                    } catch(Exception e){throw new RuntimeException(e);}
            });
            ui(()-> {
                try { ((AlertDialog)field(activity,"activeDialog")).getButton(AlertDialog.BUTTON_POSITIVE).performClick();
                } catch(Exception e){throw new RuntimeException(e);}
            });
            note("Save action submitted");
            Class<?> service=Class.forName("com.b2ss.b2.opendvrip.ExportService");
            Object companion=service.getField("Companion").get(null);
            Method stateMethod=companion.getClass().getMethod("getState");
            await(()-> {
                Object state=stateMethod.invoke(companion);
                return !(Boolean)state.getClass().getMethod("getRunning").invoke(state) && state.getClass().getMethod("getUri").invoke(state)!=null;
            },90000,"Short clip export did not publish a completed video");
            pass("Short real clip exported to a completed phone video");
            await(()->button(activity.getWindow().getDecorView(),"Play")!=null,5000,"Completed export missing from Saved");
            click("Play");
            await(()->field(activity,"localVideo")!=null && ((VideoView)field(activity,"localVideo")).isPlaying(),15000,"Saved clip did not play inside the app");
            pass("Exported clip plays inside b2.opendvrip");
            click("‹ Saved");
            click("Saved");
            ui(()-> {
                try {
                    call("cancelConnection",new Class[]{});
                    Field c=activity.getClass().getDeclaredField("connected");c.setAccessible(true);c.set(activity,false);
                    call("showDashboard",new Class[]{});
                } catch(Exception e) {throw new RuntimeException(e);}
            });
            check(button(activity.getWindow().getDecorView(),"Refresh saved files")!=null,"Saved needs an active recorder connection");
            pass("Saved remains accessible without an active recorder connection");
            click("Live"); click("Retry");
            result.putString("result","PASS "+passed+" UI/hardware checks");
            finish(Activity.RESULT_OK,result);
        } catch(Throwable e) {
            result.putString("result","FAIL after "+passed+" checks: "+e.getClass().getSimpleName());
            try {
                Class<?> service=Class.forName("com.b2ss.b2.opendvrip.ExportService");Object c=service.getField("Companion").get(null);
                Object state=c.getClass().getMethod("getState").invoke(c);
                result.putString("export_status",(String)state.getClass().getMethod("getMessage").invoke(state));
            } catch(Exception ignored) {}
            // Assertion messages contain only our own fixed descriptions.
            Throwable cause=e; while(cause.getCause()!=null)cause=cause.getCause();
            if(cause instanceof AssertionError)result.putString("assertion",cause.getMessage());
            try {
                List<?> bindings=(List<?>)field(activity,"videos");
                if(!bindings.isEmpty()) result.putString("player_status",((TextView)field(bindings.get(0),"status")).getText().toString());
            } catch(Exception ignored) {}
            finish(Activity.RESULT_CANCELED,result);
        }
    }
    private Spinner findSpinner(View root) {
        if(root instanceof Spinner)return (Spinner)root;
        if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++) {
            Spinner result=findSpinner(((ViewGroup)root).getChildAt(i));if(result!=null)return result;
        }
        return null;
    }
}
