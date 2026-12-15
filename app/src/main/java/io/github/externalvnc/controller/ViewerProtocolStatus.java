package io.github.externalvnc.controller;

import android.content.Context;
import io.github.externalvnc.R;
import io.github.externalvnc.common.RemoteProtocol;
import io.github.externalvnc.service.SessionService;

/** Desktop source cadence is not always a client-driven RFB request rate. */
final class ViewerProtocolStatus {
    private ViewerProtocolStatus() { }

    static void append(Context context, StringBuilder status, SessionService session, boolean apple) {
        status.append('\n');
        if (session.protocol() == RemoteProtocol.RDP) {
            status.append(context.getText(R.string.quality_rdp_server_push));
        } else {
            status.append(apple ? context.getText(R.string.quality_server_push)
                    : context.getString(R.string.quality_request_fps_value, session.requestFps()));
        }
    }
}
