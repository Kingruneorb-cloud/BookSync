package com.booksync.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * Answers the question the app asks Android Auto ("is a car connected?"), so a test can say
 * that a car was connected and then was not. call("set", "2") = connected, "0" = not.
 * Plain Java: it runs in the test package's own process, which has no Kotlin library.
 */
public class FakeCar extends ContentProvider {
    private SharedPreferences prefs() { return getContext().getSharedPreferences("fakecar", Context.MODE_PRIVATE); }
    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        MatrixCursor c = new MatrixCursor(new String[] {"CarConnectionState"});
        c.addRow(new Object[] {prefs().getInt("state", 0)});
        return c;
    }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        if ("set".equals(method)) prefs().edit().putInt("state", Integer.parseInt(arg)).commit();
        return new Bundle();
    }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
}
