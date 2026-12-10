package io.github.externalvnc.controller;

import android.content.Context;
import android.widget.RadioGroup;

import com.google.android.material.radiobutton.MaterialRadioButton;
import io.github.externalvnc.R;
import io.github.externalvnc.common.TouchScrollDirection;
import java.util.function.Consumer;

final class ScrollDirectionControl extends RadioGroup {
    ScrollDirectionControl(Context context, TouchScrollDirection initial, Consumer<TouchScrollDirection> changed) {
        super(context);
        setContentDescription(context.getText(R.string.settings_touch_scroll_direction));
        option(R.id.touch_scroll_natural, R.string.settings_touch_scroll_natural);
        option(R.id.touch_scroll_traditional, R.string.settings_touch_scroll_traditional);
        check(initial == TouchScrollDirection.TRADITIONAL ? R.id.touch_scroll_traditional : R.id.touch_scroll_natural);
        setOnCheckedChangeListener((group, checked) ->
                changed.accept(checked == R.id.touch_scroll_traditional
                        ? TouchScrollDirection.TRADITIONAL : TouchScrollDirection.NATURAL));
    }

    private void option(int id, int label) {
        var option = new MaterialRadioButton(getContext());
        option.setId(id);
        option.setMinHeight(Ui.dp(getContext(), 48));
        option.setText(label);
        addView(option);
    }
}
