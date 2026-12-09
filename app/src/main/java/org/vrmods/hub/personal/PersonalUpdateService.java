package org.vrmods.hub.personal;

import android.app.*;
import android.content.*;
import android.os.IBinder;
import org.vrmods.hub.LocaleText;

public final class PersonalUpdateService extends Service {
    private static final String CHANNEL="personal_updates";
    private static final int ID=45;
    public IBinder onBind(Intent intent){return null;}
    public int onStartCommand(Intent intent,int flags,int startId){startForeground(ID,notification(this,"personal.readingPack"));if(intent==null||intent.getData()==null||intent.getStringExtra("id")==null){stopSelf();return START_NOT_STICKY;}PersonalUpdates.get(this).begin(intent.getStringExtra("id"),intent.getData(),intent.getStringExtra("remote"));return START_NOT_STICKY;}
    private static Notification notification(Context context,String key){NotificationManager manager=context.getSystemService(NotificationManager.class);manager.createNotificationChannel(new NotificationChannel(CHANNEL,LocaleText.text(context,"personal.title","Personal mod updates"),NotificationManager.IMPORTANCE_LOW));Intent launch=context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());Notification.Builder builder=new Notification.Builder(context,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle(LocaleText.text(context,"personal.title","Personal mod updates")).setContentText(LocaleText.text(context,key,"Preparing mod update…")).setOngoing(true).setOnlyAlertOnce(true).setProgress(0,0,true);if(launch!=null)builder.setContentIntent(PendingIntent.getActivity(context,ID,launch,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE));return builder.build();}
    static void progress(Context context,String key){context.getSystemService(NotificationManager.class).notify(ID,notification(context,key));}
    public void onTimeout(int startId,int type){PersonalUpdates.get(this).cancel();stopSelf();}
    public void onDestroy(){stopForeground(STOP_FOREGROUND_REMOVE);super.onDestroy();}
}
