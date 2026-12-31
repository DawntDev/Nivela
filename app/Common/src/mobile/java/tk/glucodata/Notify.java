/*      This file is part of Juggluco, an Android app to receive and display         */
/*      glucose values from Freestyle Libre 2 and 3 sensors.                         */
/*                                                                                   */
/*      Copyright (C) 2021 Jaap Korthals Altes <jaapkorthalsaltes@gmail.com>         */
/*                                                                                   */
/*      Juggluco is free software: you can redistribute it and/or modify             */
/*      it under the terms of the GNU General Public License as published            */
/*      by the Free Software Foundation, either version 3 of the License, or         */
/*      (at your option) any later version.                                          */
/*                                                                                   */
/*      Juggluco is distributed in the hope that it will be useful, but              */
/*      WITHOUT ANY WARRANTY; without even the implied warranty of                   */
/*      MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.                         */
/*      See the GNU General Public License for more details.                         */
/*                                                                                   */
/*      You should have received a copy of the GNU General Public License            */
/*      along with Juggluco. If not, see <https://www.gnu.org/licenses/>.            */

package tk.glucodata;

import static android.app.Notification.FLAG_ONGOING_EVENT;
import static android.app.Notification.VISIBILITY_PUBLIC;
import static android.content.Context.NOTIFICATION_SERVICE;
import static android.graphics.Color.BLACK;
import static android.graphics.Color.WHITE;
import static tk.glucodata.Natives.getisalarm;
import static tk.glucodata.Natives.setisalarm;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Vibrator;
import android.widget.RemoteViews;

import androidx.annotation.ColorInt;

import java.text.DateFormat;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * What the phone keeps of Juggluco's notifications. Glucose and loss of signal alarms are not here: they belong
 * to dev.dawnt.nivela.alarm, the only one that obeys the switches in Settings. What remains is the notification
 * of the sensor service and the medication reminders of the classic screens. Watches have their own Notify.
 */
public class Notify {
static public final int glucosetimeoutSEC=30*11;
static public final long glucosetimeout=1000L*glucosetimeoutSEC;
static final private String LOG_ID="Notify";

static Notify onenot=null;
static void init(Context cont) {
    if(onenot==null)
        onenot=new Notify(cont);
    }

static String pureglucoseformat=null;
static public String unitlabel="mg/dL";
static void mkunitstr(Context cont,int unit) {
    Applic.unit=unit;
    pureglucoseformat=unit==1?"%.1f":"%.0f";
    unitlabel=cont.getString(unit==1?R.string.mmolL:R.string.mgdL);
    }

static DateFormat timef=DateFormat.getTimeInstance(DateFormat.SHORT);
public static void mkDateformat() {
    timef=DateFormat.getTimeInstance(DateFormat.SHORT);
    }

/* Used by the widget and the floating glucose */
@ColorInt public static int foregroundcolor=BLACK;
static public float glucosesize=117.6f;
static RemoteGlucose arrowNotify;
static void mkpaint() {
    final var metrics=Applic.app.getResources().getDisplayMetrics();
    arrowNotify=new RemoteGlucose(glucosesize,Math.min(metrics.widthPixels,metrics.heightPixels),0.12f,0,false);
    }
static public String alarmtext(int kind) {
    return Applic.getContext().getString(R.string.nothing);
    }

static final AudioManager audioManager=Build.VERSION.SDK_INT<26?null:(AudioManager)Applic.getContext().getSystemService(Context.AUDIO_SERVICE);

private static final String NUMALARM="MedicationReminder";
private static final String GLUCOSENOTIFICATION="glucoseNotification";
static private final int servicenotificationid=81431;
static private final int numalarmid=81432;
private final NotificationManager notificationManager;

private Notify(Context cont) {
    mkunitstr(cont,Natives.getunit());
    notificationManager=(NotificationManager)Applic.app.getSystemService(NOTIFICATION_SERVICE);
    createNotificationChannels(Applic.app);
    mkpaint();
    }

private void createNotificationChannels(Context context) {
    if(Build.VERSION.SDK_INT<Build.VERSION_CODES.O)
        return;
    // The glucose alarms of Juggluco had this one
    notificationManager.deleteNotificationChannel("glucoseAlarm");
    createChannel(NUMALARM,context.getString(R.string.numalarm_description));
    createChannel(GLUCOSENOTIFICATION,context.getString(R.string.notification_description));
    }
private void createChannel(String id,String description) {
    if(Build.VERSION.SDK_INT<Build.VERSION_CODES.O)
        return;
    final var channel=new NotificationChannel(id,id,NotificationManager.IMPORTANCE_HIGH);
    channel.setSound(null,null);
    channel.setDescription(description);
    notificationManager.createNotificationChannel(channel);
    }

/* Every new reading ends up in one of these. The phone itself does not sound: this only passes the alarm on to
   watches connected by the xDrip protocol. alarm: false while the previous one is still fresh. */
void lowglucose(notGlucose glucose,float gl,float rate,boolean alarm) {
    if(alarm) WearInt.alarm("LOW "+glucose.value);
    }
void verylowglucose(notGlucose glucose,float gl,float rate,boolean alarm) {
    lowglucose(glucose,gl,rate,alarm);
    }
void highglucose(notGlucose glucose,float gl,float rate,boolean alarm) {
    if(alarm) WearInt.alarm("HIGH "+glucose.value);
    }
void veryhighglucose(notGlucose glucose,float gl,float rate,boolean alarm) {
    highglucose(glucose,gl,rate,alarm);
    }
void prelowglucose(notGlucose glucose,float gl,float rate,boolean alarm) { }
void prehighglucose(notGlucose glucose,float gl,float rate,boolean alarm) { }
void normalglucose(notGlucose glucose,float gl,float rate,boolean waiting) { }
static void stoplossalarm() { }
static public void glucosestatus(boolean val) {
    Natives.setshowalways(val);
    }

/* ---- Notification of keeprunning ---- */

/* Nivela has its own foreground service that already shows the glucose. While it runs, keeprunning uses the same
   notification (same id), so that there is only one. */
static private volatile Notification shared=null;
static private volatile int sharedid=0;

static void share(int id,Notification notif) {
    final boolean first=shared==null;
    sharedid=id;
    shared=notif;
    if(first)
        shownovalue();
    }
static void unshare() {
    if(shared==null)
        return;
    shared=null;
    shownovalue();
    }
static public void foregroundnot(Service service) {
    init(service);
    final var common=shared;
    if(common!=null)
        service.startForeground(sharedid,common);
    else
        service.startForeground(servicenotificationid,onenot.servicenotification());
    }
/** The service is connected or stopped looking: say so, if it is running. */
static public void shownovalue() {
    final var service=keeprunning.theservice;
    if(service==null)
        return;
    try {
        foregroundnot(service);
        }
    catch(Throwable e) {
        Log.stack(LOG_ID,"shownovalue",e);
        }
    }
private Notification servicenotification() {
    final String message=Applic.app.getString(SensorBluetooth.blueone!=null?R.string.connectwithsensor:R.string.exchangedata);
    final Notification not=builder(GLUCOSENOTIFICATION,message).setSmallIcon(R.drawable.novalue).setOnlyAlertOnce(true).setPriority(Notification.PRIORITY_DEFAULT).build();
    not.flags|=FLAG_ONGOING_EVENT;
    return not;
    }

static final String fromnotification="FromNotification";
final static int stopalarmrequest=8;
final static int penmutable=Build.VERSION.SDK_INT>=Build.VERSION_CODES.M?PendingIntent.FLAG_IMMUTABLE:0;

@SuppressWarnings("deprecation")
private static Notification.Builder builder(String channel,String message) {
    final var intent=new Intent(Applic.app,MainActivity.class).putExtra(fromnotification,true).addCategory(Intent.CATEGORY_LAUNCHER)
        .setAction(Intent.ACTION_MAIN).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);
    final var pending=PendingIntent.getActivity(Applic.app,1001,intent,PendingIntent.FLAG_UPDATE_CURRENT|penmutable);
    final var build=Build.VERSION.SDK_INT>=Build.VERSION_CODES.O?new Notification.Builder(Applic.app,channel):new Notification.Builder(Applic.app);
    return build.setContentIntent(pending).setContentTitle(message).setVisibility(VISIBILITY_PUBLIC);
    }

/* ---- Medication reminders ---- */

@SuppressWarnings("deprecation")
public void amountalarm(String message) {
    try {
        final int kind=3;
        playring(mkring(Natives.readring(kind),kind),Natives.readalarmduration(kind),Natives.alarmhassound(kind),Natives.alarmhasflash(kind),
            Natives.alarmhasvibration(kind),Natives.getalarmdisturb(kind),kind);
        final var timemess=timef.format(System.currentTimeMillis())+": "+message;
        showpopup(timemess);
        final var views=new RemoteViews(Applic.app.getPackageName(),R.layout.numalarm);
        views.setInt(R.id.text,"setBackgroundColor",WHITE);
        views.setTextColor(R.id.text,BLACK);
        views.setTextViewText(R.id.text,timemess);
        final var build=builder(NUMALARM,message).setAutoCancel(true).setDeleteIntent(DeleteReceiver.getDeleteIntent())
            .setCategory(Notification.CATEGORY_ALARM).setSmallIcon(R.drawable.numalarm).setPriority(Notification.PRIORITY_MAX).setGroup("aa1");
        if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.N)
            build.setCustomContentView(views);
        else
            build.setContent(views);
        if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.O)
            build.setTimeoutAfter(1000L*60*60*2);
        notificationManager.notify(numalarmid,build.build());
        }
    catch(Throwable e) {
        Log.stack(LOG_ID,"amountalarm",e);
        }
    }
private static void showpopup(String message) {
    final var act=MainActivity.thisone;
    if(act==null||!act.active) {
        MainActivity.shownummessage.push(message);
        return;
        }
    act.runOnUiThread(()-> {
        if(act.isFinishing()||act.isDestroyed()||!act.active)
            MainActivity.shownummessage.push(message);
        else
            act.showindialog(message,false);
        });
    }
static public void cancelmessages() {
    if(onenot==null)
        return;
    onenot.notificationManager.cancel(servicenotificationid);
    onenot.notificationManager.cancel(numalarmid);
    }

private static AudioAttributes soundattributes() {
    final int type=Natives.getalarmSoundType();
    if(type==0)
        return ScanNfcV.audioattributes;
    return new AudioAttributes.Builder().setUsage(type==1?AudioAttributes.USAGE_NOTIFICATION:AudioAttributes.USAGE_MEDIA).build();
    }
private static Ringtone mkring(String uristr,int kind) {
    final var own=Uri.parse("android.resource://"+Applic.app.getPackageName()+"/"+R.raw.nudge);
    Ringtone ring=uristr==null||uristr.isEmpty()?null:RingtoneManager.getRingtone(Applic.app,Uri.parse(uristr));
    if(ring==null)
        ring=RingtoneManager.getRingtone(Applic.app,own);
    try {
        ring.setAudioAttributes(soundattributes());
        if(Build.VERSION.SDK_INT>=28)
            ring.setLooping(true);
        }
    catch(Throwable e) {
        Log.stack(LOG_ID,"mkring",e);
        }
    return ring;
    }
static public Ringtone mkrings(String uristr,int kind) {
    return mkring(uristr,kind);
    }

private static Runnable runstopalarm=null;
private static ScheduledFuture<?> stopschedule=null;

/** Rings for duration seconds or until {@link #stopalarm}. Also used to try out a sound. */
public static synchronized void playring(Ringtone ring,int duration,boolean sound,boolean flash,boolean vibrate,boolean disturb,int kind) {
    if(onenot==null)
        return;
    stopalarm();
    final var manager=onenot.notificationManager;
    if(sound) {
        if(disturb&&Build.VERSION.SDK_INT>=Build.VERSION_CODES.M&&manager.isNotificationPolicyAccessGranted()
            &&manager.getCurrentInterruptionFilter()!=NotificationManager.INTERRUPTION_FILTER_ALL)
            manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL);
        ring.play();
        }
    if(flash)
        Flash.start(Applic.app);
    final var vibrator=vibrate?(Vibrator)Applic.app.getSystemService(Context.VIBRATOR_SERVICE):null;
    if(vibrator!=null) {
        final long[] pattern={0,70,50,50,50,50,50,200,30};
        if(Build.VERSION.SDK_INT<26)
            vibrator.vibrate(pattern,1);
        else
            ScanNfcV.vibrates(vibrator,pattern,new int[]{0,255,150,0,255,50,0,255,50});
        }
    runstopalarm=()-> {
        if(!getisalarm())
            return;
        setisalarm(false);
        if(sound) {
            try {
                ring.stop();
                }
            catch(Throwable th) {
                Log.stack(LOG_ID,"ring.stop()",th);
                }
            }
        if(flash)
            Flash.stop();
        if(vibrator!=null)
            vibrator.cancel();
        };
    setisalarm(true);
    stopschedule=Applic.scheduler.schedule(runstopalarm,duration,TimeUnit.SECONDS);
    }
static public void stopalarm() {
    stopalarmnotsend(true);
    }
static public void stopalarmnotsend(boolean send) {
    if(!getisalarm())
        return;
    final var stopper=stopschedule;
    if(stopper!=null) {
        stopper.cancel(false);
        stopschedule=null;
        }
    final var runner=runstopalarm;
    if(runner!=null) {
        if(send)
            Applic.app.numdata.stopalarm();
        runner.run();
        }
    }
}
