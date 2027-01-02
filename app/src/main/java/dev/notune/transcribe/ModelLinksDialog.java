package dev.notune.transcribe;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

/** Websites of the curated models, for a manual download and import. */
final class ModelLinksDialog {
    /** Names are proper nouns and stay untranslated; descriptions are string resources so they localize. */
    private static final class ModelLink {
        final String name;
        final int descRes;
        final String size;
        final String url;

        ModelLink(String name, int descRes, String size, String url) {
            this.name = name;
            this.descRes = descRes;
            this.size = size;
            this.url = url;
        }
    }

    private ModelLinksDialog() {}

    static void show(AppCompatActivity activity, Runnable noBrowser) {
        List<ModelLink> links = new ArrayList<>();
        for (ModelDescriptor model : ModelCatalog.curatedDownloads()) {
            links.add(new ModelLink(model.displayName, R.string.model_desc_source,
                    Formatter.formatShortFileSize(activity, model.byteSize), model.sourceUrl));
        }
        links.add(new ModelLink("huggingface.co/handy-computer",
                R.string.model_desc_browse, "", "https://huggingface.co/handy-computer"));
        ArrayAdapter<ModelLink> adapter = new ArrayAdapter<ModelLink>(
                activity, R.layout.item_model_link, links) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View row = convertView != null ? convertView
                        : activity.getLayoutInflater().inflate(R.layout.item_model_link, parent, false);
                ModelLink link = links.get(position);
                ((TextView) row.findViewById(R.id.txt_link_name)).setText(link.name);
                ((TextView) row.findViewById(R.id.txt_link_size)).setText(link.size);
                ((TextView) row.findViewById(R.id.txt_link_desc)).setText(link.descRes);
                return row;
            }
        };
        new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.models_links_title)
                .setAdapter(adapter, (d, which) -> {
                    Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(links.get(which).url));
                    try {
                        activity.startActivity(view);
                    } catch (ActivityNotFoundException e) {
                        noBrowser.run();
                    }
                })
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }
}
