package io.github.externalvnc.controller;

import android.content.Context;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.card.MaterialCardView;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import io.github.externalvnc.R;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.RemoteProtocol;

final class ConnectionCards extends RecyclerView.Adapter<ConnectionCards.Card> {
    private final Consumer<ConnectionProfile> connect;
    private final BiConsumer<View, ConnectionProfile> actions;
    private List<ConnectionProfile> profiles = java.util.Collections.emptyList();
    private String defaultId;

    ConnectionCards(Consumer<ConnectionProfile> connect, BiConsumer<View, ConnectionProfile> actions) {
        this.connect = connect;
        this.actions = actions;
    }

    void show(List<ConnectionProfile> profiles, String defaultId) {
        this.profiles = profiles;
        this.defaultId = defaultId;
        notifyDataSetChanged();
    }

    @Override public int getItemCount() { return profiles.size(); }

    @Override public Card onCreateViewHolder(ViewGroup parent, int viewType) {
        Context context = parent.getContext();
        MaterialCardView card = new MaterialCardView(context);
        card.setId(R.id.connection_card);
        RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(-1, -2);
        params.bottomMargin = Ui.dp(context, 8);
        card.setLayoutParams(params);
        card.setCardElevation(0);
        card.setStrokeWidth(Ui.dp(context, 1));
        card.setStrokeColor(Ui.color(context, com.google.android.material.R.attr.colorOutlineVariant));
        card.setClickable(true);
        card.setFocusable(true);

        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPaddingRelative(Ui.dp(context, 14), Ui.dp(context, 10), Ui.dp(context, 4), Ui.dp(context, 10));
        ImageView icon = new ImageView(context);
        icon.setImageResource(R.drawable.ic_computer);
        icon.setImageTintList(ColorStateList.valueOf(Ui.color(context, androidx.appcompat.R.attr.colorPrimary)));
        row.addView(icon, new LinearLayout.LayoutParams(Ui.dp(context, 28), Ui.dp(context, 28)));

        LinearLayout labels = Ui.column(context);
        labels.setPaddingRelative(Ui.dp(context, 14), 0, Ui.dp(context, 6), 0);
        TextView title = Ui.text(context, "", com.google.android.material.R.style.TextAppearance_Material3_TitleMedium);
        TextView detail = Ui.text(context, "", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        detail.setTextColor(Ui.color(context, com.google.android.material.R.attr.colorOnSurfaceVariant));
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        detail.setMaxLines(2);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        labels.addView(title);
        labels.addView(detail);
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));

        ImageButton more = new ImageButton(context, null, androidx.appcompat.R.attr.actionOverflowButtonStyle);
        more.setId(R.id.connection_actions);
        more.setImageResource(R.drawable.ic_more);
        more.setImageTintList(ColorStateList.valueOf(Ui.color(context, com.google.android.material.R.attr.colorOnSurface)));
        row.addView(more, new LinearLayout.LayoutParams(Ui.dp(context, 48), Ui.dp(context, 48)));
        card.addView(row);
        return new Card(card, title, detail, more);
    }

    @Override public void onBindViewHolder(Card card, int position) {
        ConnectionProfile profile = profiles.get(position);
        Context context = card.itemView.getContext();
        card.title.setText(profile.id.equals(defaultId)
                ? context.getString(R.string.profile_default_title, profile.name) : profile.name);
        String host = profile.host;
        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
        int auth = switch (profile.protocol) {
            case VNC -> Ui.authLabel(profile.authMode);
            case RDP -> R.string.profile_rdp_auth;
            case APPLE_HP -> R.string.profile_apple_hp;
        };
        card.detail.setText(context.getString(R.string.profile_details,
                host + ":" + profile.port, context.getString(Ui.connectionLabel(profile.connectionMode)),
                context.getString(auth)));
        card.more.setContentDescription(context.getString(R.string.profile_actions, profile.name));
        card.itemView.setOnClickListener(view -> connect.accept(profile));
        card.more.setOnClickListener(view -> actions.accept(view, profile));
    }

    static final class Card extends RecyclerView.ViewHolder {
        final TextView title, detail;
        final ImageButton more;

        Card(View root, TextView title, TextView detail, ImageButton more) {
            super(root);
            this.title = title;
            this.detail = detail;
            this.more = more;
        }
    }
}
