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
/*                                                                                   */
/*      Fri Jan 27 15:32:11 CET 2023                                                 */


package tk.glucodata;

import static android.view.View.INVISIBLE;
import static android.view.View.VISIBLE;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static tk.glucodata.Applic.mgdLmult;
import static tk.glucodata.Log.doLog;
import static tk.glucodata.settings.Settings.removeContentView;
import static tk.glucodata.util.getbutton;
import static tk.glucodata.util.getcheckbox;

import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

class Watch {
static private final boolean TestBridge=BuildConfig.DEBUG;
static private float glucose=80f;
static private float trend=-5.2f;
static private final  String LOG_ID="Watch";

static public void show(MainActivity context) {
           var watchdrip=getcheckbox(context,"Watchdrip", SuperGattCallback.doWearInt);
        watchdrip.setOnCheckedChangeListener(
            (buttonView,  isChecked) ->  {
                Natives.setwatchdrip(isChecked);
                tk.glucodata.watchdrip.set(isChecked);
                });
       var gadget=getcheckbox(context,"GadgetBridge", SuperGattCallback.doGadgetbridge);
        gadget.setOnCheckedChangeListener(
            (buttonView,  isChecked) ->  {
                Natives.setgadgetbridge(isChecked);
                SuperGattCallback.doGadgetbridge=isChecked;
                });
    var test=TestBridge?getbutton(context,"Test"):null;
    View[] mibandrow;
    if(TestBridge) {
        test.setOnClickListener(v-> {
            int mgdl;
            trend += 0.6f;
            if (trend > 5f)
                trend = -5f;
            if(Applic.unit==1) {
                glucose += 0.6f;
                if (glucose > 28f)
                    glucose = 2.2f;

            mgdl=(int)Math.round(glucose*mgdLmult);
            }
            else {
                glucose += 13f;
                if (glucose > 500f)
                    glucose = 40f;
                mgdl=(int)glucose;

            }
                
                Gadgetbridge.sendglucose(""+glucose,mgdl,glucose,trend, System.currentTimeMillis());
                });

        mibandrow=new View[]{watchdrip,gadget,test};
        }
    else  {
        mibandrow=new View[]{watchdrip,gadget};
        }
    var usexdripserver=Natives.getusexdripwebserver();
    var server=getcheckbox(context,R.string.webserver,usexdripserver);
    server.setOnCheckedChangeListener( (buttonView,  isChecked) -> Natives.setusexdripwebserver(isChecked));
    var serverconfig=getbutton(context,R.string.config);
    var Ok=getbutton(context,R.string.ok);
    var Help=getbutton(context,R.string.helpname);
    Help.setOnClickListener(v-> {
        context.themeLightBars();
        help.help(R.string.watchinfo,context,l->context.lightBars(!Natives.getInvertColors( ))); 
        });

    var layout=new Layout(context,(l,w,h)-> {
    /*
        var width= GlucoseCurve.getwidth();
        if(width>w)
            l.setX((width-w)/2);
      l.setY(MainActivity.systembarTop);
*/
        return new int[] {w,h};
        },mibandrow,new View[]{server,serverconfig},new View[]{Help,Ok} );
    float density=GlucoseCurve.metrics.density;
    int laypad=(int)(density*4.0);
    layout.setPadding(laypad*2,laypad*2,laypad*2,laypad);

    layout.setBackgroundColor( Applic.backgroundcolor);
    var  params =    
            new FrameLayout.LayoutParams(
                    WRAP_CONTENT,
                    WRAP_CONTENT,
                    Gravity.CENTER_HORIZONTAL| Gravity.CENTER);

    context.addMyContentView(layout, params);
    Ok.setOnClickListener(
        v -> {
        context.poponback();
        removeContentView(layout);
        context.hideSystemUI(); 
        if(Menus.on) {
            Menus.show(context);
            }
        });



    context.setonback(()-> { removeContentView(layout);
        context.hideSystemUI(); });

    serverconfig.setOnClickListener(v->{
            Nightscout.show(context,layout);
            });
    }
    

}



