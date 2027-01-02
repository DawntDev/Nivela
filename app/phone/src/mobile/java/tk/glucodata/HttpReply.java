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
/*      Thu Mar 23 21:04:47 CET 2023                                                 */


package tk.glucodata;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;

import org.json.JSONException;
import org.json.JSONObject;

import static tk.glucodata.Log.doLog;

/** Reads the answers of the web services. */
class HttpReply {
private static final String LOG_ID="HttpReply";
final static String nothing=Applic.getContext().getString(R.string.triednothing).intern();
final static String success=Applic.getContext().getString(R.string.success).intern();

static String getstring(HttpURLConnection con)  throws IOException{
    try(BufferedReader in = new BufferedReader(new InputStreamReader(con.getInputStream()))) {
        StringBuffer response = new StringBuffer();
        String inputLine;
        while ((inputLine = in.readLine()) != null) {
            response.append(inputLine);
            }
        return response.toString();
        }
    finally {
        con.disconnect();
        }
    }

static JSONObject  readJSONObject(HttpURLConnection urlConnection)  throws IOException, JSONException {
    String ant=getstring(urlConnection);
    if(doLog) {
        Log.format("%s: readJSONObject len=%d %s\n",LOG_ID,ant.length(),ant);
        }
     return new JSONObject(ant);
    }
}
