package msga.android;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.widget.ArrayAdapter;
import android.widget.ListView;

import java.io.File;
import java.util.Arrays;

public final class ViewerTestActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        File dir = getExternalFilesDir(null);
        File[] files = dir != null ? dir.listFiles(File::isFile) : null;
        if (files == null)
            files = new File[0];
        Arrays.sort(files);
        File[] list = files;
        String[] names = new String[list.length];
        for (int i = 0; i < list.length; ++i)
            names[i] = list[i].getName();

        ListView view = new ListView(this);
        view.setBackgroundColor(Color.DKGRAY);
        view.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, names));
        view.setOnItemClickListener((parent, item, position, id) -> FileViewer.show(this, list[position]));
        setContentView(view);

        String probe = getIntent().getStringExtra("probe");
        if (probe != null && dir != null)
            new Thread(() -> DecodeProbe.run(new File(dir, probe))).start();
        String name = getIntent().getStringExtra("name");
        if (name != null && dir != null)
            view.post(() -> FileViewer.show(this, new File(dir, name)));
    }
}
