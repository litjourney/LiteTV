package com.cabletv.player.ui;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.animation.Animation;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.LinearSmoothScroller;
import androidx.recyclerview.widget.RecyclerView;
import com.cabletv.player.R;
import com.cabletv.player.config.AppConfig;
import com.cabletv.player.config.ChannelNavigator;
import com.cabletv.player.epg.EpgCache;
import com.cabletv.player.epg.EpgManager;
import com.cabletv.player.model.Channel;
import android.graphics.drawable.Drawable;
import android.util.Log;
import com.bumptech.glide.Glide;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.engine.GlideException;
import com.bumptech.glide.request.RequestListener;
import com.bumptech.glide.request.target.Target;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The channel column: numbers, names, the programme on air and its next.
 *
 * <p>A file of its own rather than a nested class: the list component was 1492 lines, and the
 * three adapters account for about 600 of them without sharing any state with it.
 */
public class ChannelListAdapter extends RecyclerView.Adapter<ChannelListAdapter.ChannelViewHolder> {
    private final Context mContext;
    private final ChannelNavigator mNavigator;
    private List<Channel> mChannels = new ArrayList<>();
    /** Flat playlist index of each row, which is also the number the viewer can type. */
    private List<Integer> mChannelNumbers = new ArrayList<>();
    private int mCurrentIndex = -1;
    private int mSelectedIndex = 0;
    private boolean mFocusOnChannels = true;
    /** True when at least one channel in the visible group carries a logo URL. */
    private boolean mHasAnyLogo = false;
    private EpgManager mEpgManager;
    private RowClickCallback mRowClickCallback;

    private final RowLabelScroller mScroller;

    public ChannelListAdapter(Context context, ChannelNavigator navigator,
                              RowLabelScroller scroller) {
        mScroller = scroller;
        mContext = context;
        mNavigator = navigator;
    }

    public void setRowClickListener(RowClickCallback callback) {
        mRowClickCallback = callback;
    }

    public void setEpgManager(EpgManager epgManager) {
        mEpgManager = epgManager;
        notifyDataSetChanged();
    }

    public void updateData(List<Channel> channels, List<Integer> flatIndices,
                           int currentPosition, int selectedPosition) {
        mChannels = new ArrayList<>(channels);
        mChannelNumbers = new ArrayList<>(flatIndices);
        mCurrentIndex = currentPosition;
        mSelectedIndex = selectedPosition;
        mHasAnyLogo = hasAnyLogo(mChannels);
        notifyDataSetChanged();
    }

    static boolean hasAnyLogo(List<Channel> channels) {
        if (channels == null) {
            return false;
        }
        for (Channel channel : channels) {
            if (channel != null && channel.logo != null && !channel.logo.trim().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    public void setCurrentChannel(int position) {
        int oldIndex = mCurrentIndex;
        mCurrentIndex = position;
        if (oldIndex >= 0) {
            notifyItemChanged(oldIndex);
        }
        if (mCurrentIndex >= 0) {
            notifyItemChanged(mCurrentIndex);
        }
    }

    public void setSelectedChannel(int oldPosition, int newPosition) {
        mSelectedIndex = newPosition;
        if (oldPosition >= 0) {
            notifyItemChanged(oldPosition);
        }
        if (newPosition >= 0) {
            notifyItemChanged(newPosition);
        }
    }

    /** Re-runs the bind pass on the highlighted row next frame once it knows its measured width. */
    void rebindAfterLayout(android.view.ViewGroup list) {
        list.post(() -> {
            if (mSelectedIndex >= 0 && mSelectedIndex < mChannels.size()) {
                notifyItemChanged(mSelectedIndex);
            }
        });
    }

    public void setFocusOnChannels(boolean focus) {
        if (mFocusOnChannels != focus) {
            mFocusOnChannels = focus;
            if (mSelectedIndex >= 0 && mSelectedIndex < mChannels.size()) {
                notifyItemChanged(mSelectedIndex);
            }
        }
    }

    @NonNull
    @Override
    public ChannelViewHolder onCreateViewHolder(@NonNull android.view.ViewGroup parent, int viewType) {
        LinearLayout view = new LinearLayout(mContext);
        view.setOrientation(LinearLayout.VERTICAL);
        RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                dp2px(ChannelListComponent.CHANNEL_ROW_HEIGHT_DP));
        lp.setMargins(dp2px(6), dp2px(2), dp2px(6), dp2px(2));
        view.setLayoutParams(lp);
        view.setPadding(dp2px(8), dp2px(4), dp2px(8), dp2px(4));
        return new ChannelViewHolder(view, mContext, mScroller);
    }

    @Override
    public void onBindViewHolder(@NonNull ChannelViewHolder holder, int position) {
        Channel channel = mChannels.get(position);
        int number = position < mChannelNumbers.size() ? mChannelNumbers.get(position) + 1 : 0;
        holder.setChannel(channel, number, position == mSelectedIndex, position == mCurrentIndex,
                mEpgManager, mFocusOnChannels,
                mNavigator != null && mNavigator.isFavorite(channel), mHasAnyLogo);
        holder.itemView.setOnClickListener(v -> {
            if (mRowClickCallback != null) {
                mRowClickCallback.onRowClick(position);
            }
        });
    }

    @Override
    public int getItemCount() {
        return mChannels.size();
    }

    static class ChannelViewHolder extends RecyclerView.ViewHolder {
        private final LinearLayout container;
        private final TextView numberView;
        private final ImageView logoView;
        private final LinearLayout textContainer;
        private final TextView nameView;
        private final TextView epgView;
        private final TextView favoriteView;
        private final Context context;

        private final RowLabelScroller mLabelScroller;

        ChannelViewHolder(LinearLayout itemView, Context context, RowLabelScroller scroller) {
            super(itemView);
            mLabelScroller = scroller;
            this.context = context;
            this.container = itemView;
            container.setOrientation(LinearLayout.HORIZONTAL);
            container.setGravity(Gravity.CENTER_VERTICAL);

            // The number the viewer can type on the remote to reach this channel
            numberView = new TextView(context);
            numberView.setTextColor(0xFF64748B);
            numberView.setTextSize(13);
            numberView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            numberView.setSingleLine(true);
            numberView.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            numberView.setLayoutParams(new LinearLayout.LayoutParams(
                    dp2px(26),
                    LinearLayout.LayoutParams.MATCH_PARENT));
            container.addView(numberView);

            // Logo with refined background pill holder
            logoView = new ImageView(context);
            logoView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            logoView.setBackgroundResource(R.drawable.bg_channel_logo_holder);
            logoView.setPadding(dp2px(4), dp2px(2), dp2px(4), dp2px(2));
            LinearLayout.LayoutParams logoParams = new LinearLayout.LayoutParams(
                    dp2px(42),
                    dp2px(34));
            logoParams.leftMargin = dp2px(8);
            logoView.setLayoutParams(logoParams);
            container.addView(logoView);

            // Text container
            textContainer = new LinearLayout(context);
            textContainer.setOrientation(LinearLayout.VERTICAL);
            textContainer.setGravity(Gravity.CENTER_VERTICAL);
            textContainer.setLayoutParams(new LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    1.0f));
            textContainer.setPadding(dp2px(8), 0, 0, 0);

            nameView = new TextView(context);
            nameView.setTextColor(0xFFE2E8F0);
            nameView.setTextSize(16);
            nameView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            nameView.setSingleLine(true);
            nameView.setEllipsize(android.text.TextUtils.TruncateAt.END);
            nameView.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            textContainer.addView(nameView);

            epgView = new TextView(context);
            epgView.setTextColor(0xFF64748B);
            epgView.setTextSize(12);
            epgView.setMaxLines(1);
            epgView.setEllipsize(android.text.TextUtils.TruncateAt.END);
            epgView.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            textContainer.addView(epgView);

            container.addView(textContainer);

            favoriteView = new TextView(context);
            favoriteView.setText("★");
            favoriteView.setTextColor(0xFFFFB800);
            favoriteView.setTextSize(13);
            favoriteView.setGravity(Gravity.CENTER_VERTICAL);
            favoriteView.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT));
            container.addView(favoriteView);
        }

            /** Whether this holder's subtitle should be scrolling right now. */
            private boolean mEpgMarqueeWanted;

            /**
             * Starts or stops the subtitle marquee, and re-applies it once the row has been
             * measured: a marquee started before the view knows its width never runs, which is
             * what left a truncated subtitle sitting still.
             */
            private void applyEpgMarquee(boolean wanted) {
                mEpgMarqueeWanted = wanted;
                ChannelListComponent.applyMarquee(mLabelScroller, epgView, wanted);
            }

        void setChannel(Channel channel, int number, boolean isSelected, boolean isCurrent,
                        EpgManager epgManager, boolean focusOnChannels, boolean isFavorite,
                        boolean hasAnyLogo) {
            nameView.setText(channel.name);
            numberView.setText(number > 0 ? String.valueOf(number) : "");
            favoriteView.setVisibility(isFavorite ? View.VISIBLE : View.GONE);

            // Collapse the logo slot completely on playlists with no logos so channel names align
            // cleanly and gain extra width; on mixed playlists hide missing/failed logos without
            // leaving an empty rounded box behind.
            String logoUrl = channel.logo == null ? "" : channel.logo.trim();
            if (!hasAnyLogo) {
                clearLogo();
                logoView.setVisibility(View.GONE);
            } else if (!logoUrl.isEmpty()) {
                logoView.setVisibility(View.VISIBLE);
                try {
                    Glide.with(context)
                            .load(logoUrl)
                            .centerInside()
                            .listener(new RequestListener<Drawable>() {
                                @Override
                                public boolean onLoadFailed(@Nullable GlideException e, Object model,
                                                            Target<Drawable> target,
                                                            boolean isFirstResource) {
                                    logoView.post(() -> logoView.setVisibility(View.INVISIBLE));
                                    return false;
                                }

                                @Override
                                public boolean onResourceReady(Drawable resource, Object model,
                                                               Target<Drawable> target,
                                                               DataSource dataSource,
                                                               boolean isFirstResource) {
                                    logoView.setVisibility(View.VISIBLE);
                                    return false;
                                }
                            })
                            .into(logoView);
                } catch (Exception ignored) {
                    logoView.setImageDrawable(null);
                    logoView.setVisibility(View.INVISIBLE);
                }
            } else {
                clearLogo();
                logoView.setVisibility(View.INVISIBLE);
            }

            float targetScale;
            if (isSelected && focusOnChannels) {
                nameView.setTextColor(0xFF00E5FF);
                numberView.setTextColor(0xFF00E5FF);
                nameView.setTextSize(17);
                container.setBackgroundResource(R.drawable.channel_item_selected_bg);
                targetScale = 1.03f;
            } else if (isSelected && !focusOnChannels) {
                // Selected but focus on another panel - dimmer highlight
                nameView.setTextColor(0xFF66E5FF);
                numberView.setTextColor(0xFF66E5FF);
                nameView.setTextSize(16);
                container.setBackgroundResource(R.drawable.channel_item_selected_dim_bg);
                targetScale = 1.0f;
            } else if (isCurrent) {
                nameView.setTextColor(0xFFFFFFFF);
                numberView.setTextColor(0xFF00E676);
                nameView.setTextSize(16);
                container.setBackgroundColor(0x00000000);
                targetScale = 1.0f;
            } else {
                nameView.setTextColor(0xFFE2E8F0);
                numberView.setTextColor(0xFF64748B);
                nameView.setTextSize(16);
                container.setBackgroundColor(0x00000000);
                targetScale = 1.0f;
            }
            if (Math.abs(container.getScaleX() - targetScale) > 0.001f
                    || Math.abs(container.getScaleY() - targetScale) > 0.001f) {
                container.animate()
                        .scaleX(targetScale)
                        .scaleY(targetScale)
                        .setDuration(150)
                        .start();
            }

            // Show EPG info if enabled
            if (AppConfig.isEpgDisplayEnabled() && epgManager != null) {
                String epgInfo = epgManager.getCurrentProgramInfo(channel);
                if (epgInfo != null && !epgInfo.isEmpty()) {
                    epgView.setText(epgInfo);
                    epgView.setVisibility(android.view.View.VISIBLE);
                    // The programme name under the highlighted channel scrolls when it does not
                    // fit, which is the row the viewer is reading.
                    applyEpgMarquee(isSelected && focusOnChannels);
                } else {
                    epgView.setVisibility(android.view.View.GONE);
                }
            } else {
                epgView.setVisibility(android.view.View.GONE);
            }
        }

        private void clearLogo() {
            try {
                Glide.with(context).clear(logoView);
            } catch (Exception ignored) {
                // Context may be torn down during shutdown.
            }
            logoView.setImageDrawable(null);
        }

        private int dp2px(int dp) {
            return Math.round(context.getResources().getDisplayMetrics().density * dp);
        }
    }

    private int dp2px(int dp) {
        return Math.round(mContext.getResources().getDisplayMetrics().density * dp);
    }
}
