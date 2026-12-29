use std::{any::Any, marker::PhantomData};

use futures::future;
use stremio_derive::Model;

use crate::{
    models::{
        common::Loadable,
        ctx::Ctx,
        player::{Player, Selected, VideoParams},
    },
    runtime::{
        msg::{Action, ActionCtx, ActionLoad, ActionPlayer},
        EnvFutureExt, Runtime, RuntimeAction,
    },
    types::{
        addon::{Descriptor, Manifest, ResourcePath, ResourceRequest, ResourceResponse},
        library::LibraryItem,
        resource::{MetaItem, MetaItemPreview, SeriesInfo, Stream, Subtitles, Video},
    },
    unit_tests::{TestEnv, FETCH_HANDLER},
};

const BASE: &str = "https://addon.test/manifest.json";
const TITLE: &str = "tt0000303";
const FIRST: &str = "tt0000303:1:1";
const SECOND: &str = "tt0000303:1:2";
const LAST: &str = "tt0000303:1:3";

#[derive(Model, Default, Clone, Debug)]
#[model(TestEnv)]
struct TestModel {
    ctx: Ctx,
    player: Player,
}

type Core = Runtime<TestEnv, TestModel>;

fn stream() -> Stream {
    serde_json::from_value(serde_json::json!({"url": "https://media.test/video"})).unwrap()
}

fn metadata() -> MetaItem {
    MetaItem {
        preview: MetaItemPreview {
            id: TITLE.into(),
            r#type: "series".into(),
            name: "Updated series name".into(),
            ..Default::default()
        },
        videos: (1..=3)
            .map(|episode| Video {
                id: format!("{TITLE}:1:{episode}"),
                series_info: Some(SeriesInfo { season: 1, episode }),
                ..Default::default()
            })
            .collect(),
    }
}

fn with_player(saved_position: u64, test: impl FnOnce(&Core)) {
    let _guard = TestEnv::reset().unwrap();
    *FETCH_HANDLER.write().unwrap() = Box::new(|request| {
        let response = if request.url.ends_with("/meta/series/other.json") {
            let mut meta = metadata();
            meta.preview.id = "other".into();
            meta.videos.clear();
            ResourceResponse::Meta { meta }
        } else if request.url.contains("/meta/") {
            ResourceResponse::Meta { meta: metadata() }
        } else if request.url.contains("/stream/") {
            ResourceResponse::Streams {
                streams: vec![stream()],
            }
        } else if request.url.contains("/subtitles/") {
            ResourceResponse::Subtitles {
                subtitles: vec![Subtitles::default()],
            }
        } else {
            panic!("Unexpected request {request:?}");
        };
        future::ok(Box::new(response) as Box<dyn Any + Send>).boxed_env()
    });
    let mut model = TestModel::default();
    model.ctx.profile.addons = vec![Descriptor {
        transport_url: BASE.parse().unwrap(),
        manifest: Manifest {
            types: vec!["series".into()],
            resources: vec!["subtitles".into()],
            ..Default::default()
        },
        flags: Default::default(),
    }];
    let mut item = LibraryItem::from((&metadata().preview, PhantomData::<TestEnv>));
    item.name = "Saved series name".into();
    item.state.video_id = Some(FIRST.into());
    item.state.time_offset = saved_position;
    item.state.duration = 600_000;
    model.ctx.library.items.insert(TITLE.into(), item);
    let (core, _rx) = Core::new(model, vec![], 1000);
    test(&core);
}

fn load(video: &str) -> Action {
    load_title(TITLE, video)
}

fn load_title(title: &str, video: &str) -> Action {
    let request = |resource, id| {
        ResourceRequest::new(
            BASE.parse().unwrap(),
            ResourcePath::without_extra(resource, "series", id),
        )
    };
    Action::Load(ActionLoad::Player(Box::new(Selected {
        stream: stream(),
        stream_request: Some(request("stream", video)),
        meta_request: Some(request("meta", title)),
        subtitles_path: Some(ResourcePath::without_extra("subtitles", "series", video)),
        local_meta: None,
    })))
}

fn seek(time: u64) -> Action {
    Action::Player(ActionPlayer::Seek {
        time,
        duration: 600_000,
        device: "Kleer".into(),
    })
}

fn request_subtitles() -> Action {
    Action::Player(ActionPlayer::VideoParamsChanged {
        video_params: Some(VideoParams {
            hash: None,
            size: None,
            filename: None,
        }),
    })
}

fn report(time: u64, duration: u64) -> Action {
    Action::Player(ActionPlayer::TimeChanged {
        time,
        duration,
        device: "Kleer".into(),
    })
}

// TestEnv runs the async resource replies only after the synchronous actions in
// each batch, including their immediate Library updates, have all completed.
fn dispatch(core: &Core, actions: impl IntoIterator<Item = Action>) {
    TestEnv::run(|| {
        for action in actions {
            core.dispatch(RuntimeAction {
                field: None,
                action,
            });
        }
    });
}

fn assert_place(item: &LibraryItem, video: &str, time: u64, duration: u64) {
    assert_eq!(item.state.video_id.as_deref(), Some(video));
    assert_eq!(
        (item.state.time_offset, item.state.duration),
        (time, duration)
    );
}

fn assert_saved(core: &Core, video: &str, time: u64, duration: u64) {
    assert_place(
        &core.model().unwrap().ctx.library.items[TITLE],
        video,
        time,
        duration,
    );
}

fn assert_final_save(core: &Core) {
    {
        let model = core.model().unwrap();
        assert_eq!(model.ctx.library.items[TITLE].state.time_offset, 2_000);
        let item = model.player.library_item.as_ref().unwrap();
        assert_place(item, FIRST, 120_000, 600_000);
        assert_eq!(item.state.time_watched, 118_000);
    }
    dispatch(core, [Action::Unload]);
    assert_saved(core, FIRST, 120_000, 600_000);
}

#[test]
fn late_next_stream_keeps_unflushed_progress() {
    with_player(2_000, |core| {
        // Reuse the series metadata so only the next stream is outstanding.
        dispatch(core, [load(LAST)]);
        dispatch(core, [load(FIRST), seek(2_000), report(120_000, 600_000)]);
        assert!(matches!(
            core.model()
                .unwrap()
                .player
                .next_streams
                .as_ref()
                .unwrap()
                .content,
            Some(Loadable::Ready(_))
        ));
        assert_final_save(core);
    });
}

#[test]
fn late_subtitles_keep_unflushed_progress() {
    with_player(2_000, |core| {
        dispatch(core, [load(FIRST)]);
        dispatch(
            core,
            [request_subtitles(), seek(2_000), report(120_000, 600_000)],
        );
        assert!(matches!(
            core.model().unwrap().player.subtitles[0].content,
            Some(Loadable::Ready(_))
        ));
        assert_final_save(core);
    });
}

#[test]
fn late_metadata_keeps_a_restoring_seek_until_unload() {
    with_player(120_000, |core| {
        // The previous session has already used this 90-second flush interval.
        dispatch(core, [load(FIRST), seek(120_000), Action::Unload]);
        dispatch(core, [load(SECOND), seek(120_000)]);
        {
            let model = core.model().unwrap();
            let item = model.player.library_item.as_ref().unwrap();
            assert_eq!(item.name, "Updated series name");
            assert_place(item, FIRST, 120_000, 600_000);
        }
        dispatch(core, [Action::Unload]);
        assert_saved(core, FIRST, 120_000, 600_000);
    });
}

#[test]
fn cancelling_or_abandoning_another_episode_never_publishes_a_reset() {
    with_player(120_000, |core| {
        let before = core.model().unwrap().ctx.library.items[TITLE].clone();
        dispatch(core, [load(SECOND), Action::Unload]);
        assert_eq!(core.model().unwrap().ctx.library.items[TITLE], before);
        for video in [SECOND, LAST, LAST] {
            dispatch(core, [load(video)]);
            assert_eq!(core.model().unwrap().ctx.library.items[TITLE], before);
            dispatch(
                core,
                [
                    Action::Player(ActionPlayer::PausedChanged { paused: true }),
                    Action::Unload,
                ],
            );
            assert_eq!(core.model().unwrap().ctx.library.items[TITLE], before);
        }
    });
}

#[test]
fn metadata_enriches_a_new_episode_without_reversing_a_backward_seek() {
    with_player(120_000, |core| {
        let rewind = Action::Player(ActionPlayer::Seek {
            time: 4_000,
            duration: 420_000,
            device: "Kleer".into(),
        });
        dispatch(
            core,
            [
                load(SECOND),
                report(60_000, 420_000),
                rewind,
                report(2_000, 420_000),
            ],
        );
        {
            let model = core.model().unwrap();
            assert_place(&model.ctx.library.items[TITLE], SECOND, 60_000, 420_000);
            let item = model.player.library_item.as_ref().unwrap();
            assert_eq!(item.name, "Updated series name");
            assert_place(item, SECOND, 4_000, 420_000);
            assert_eq!(item.state.time_watched, 0);
        }
        dispatch(core, [Action::Unload]);
        assert_saved(core, SECOND, 4_000, 420_000);
    });
}

#[test]
fn late_subtitles_keep_watched_marks_and_credits_advance_only_once() {
    with_player(2_000, |core| {
        dispatch(core, [load(FIRST)]);
        dispatch(
            core,
            [request_subtitles(), seek(2_000), report(590_000, 600_000)],
        );
        dispatch(core, [Action::Unload]);
        let model = core.model().unwrap();
        let item = &model.ctx.library.items[TITLE];
        assert_place(item, SECOND, 1, 600_000);
        assert_eq!(item.state.times_watched, 1);
        assert_eq!(item.state.flagged_watched, 0);
        let watched = item.state.watched_bitfield(&metadata().videos);
        assert!(watched.get_video(FIRST));
        assert!(!watched.get_video(SECOND));
    });
}

#[test]
fn an_empty_report_in_the_credits_leaves_the_opened_episode_unplayed() {
    with_player(590_000, |core| {
        dispatch(core, [load(SECOND), report(0, 0)]);
        dispatch(core, [Action::Unload]);
        assert_saved(core, SECOND, 1, 600_000);
    });
}

#[test]
fn unrelated_library_changes_do_not_replace_unflushed_progress() {
    with_player(2_000, |core| {
        dispatch(core, [load(FIRST)]);
        dispatch(core, [seek(2_000), report(120_000, 600_000)]);
        let other = MetaItemPreview {
            id: "other".into(),
            r#type: "movie".into(),
            ..Default::default()
        };
        dispatch(core, [Action::Ctx(ActionCtx::AddToLibrary(other))]);
        assert_final_save(core);
    });
}

#[test]
fn membership_edits_keep_progress_but_an_explicit_rewind_takes_effect() {
    with_player(2_000, |core| {
        dispatch(core, [load(FIRST)]);
        dispatch(core, [seek(2_000), report(120_000, 600_000)]);
        dispatch(
            core,
            [Action::Ctx(ActionCtx::AddToLibrary(metadata().preview))],
        );
        {
            let model = core.model().unwrap();
            let item = model.player.library_item.as_ref().unwrap();
            assert!(!item.removed && !item.temp);
            assert_place(item, FIRST, 120_000, 600_000);
        }
        dispatch(
            core,
            [
                Action::Ctx(ActionCtx::RewindLibraryItem(TITLE.into())),
                Action::Unload,
            ],
        );
        assert_saved(core, FIRST, 0, 600_000);
    });
}

#[test]
fn a_new_title_does_not_inherit_reports_or_metadata_from_the_previous_one() {
    with_player(2_000, |core| {
        dispatch(
            core,
            [
                load(FIRST),
                seek(2_000),
                report(120_000, 600_000),
                Action::Player(ActionPlayer::PausedChanged { paused: true }),
                load_title("other", "other:1:1"),
            ],
        );
        {
            let model = core.model().unwrap();
            let item = model.player.library_item.as_ref().unwrap();
            assert_eq!(item.id, "other");
            assert_eq!(item.state.video_id, None);
            assert_eq!(item.state.time_offset, 0);
        }
        dispatch(core, [Action::Unload]);
        assert_saved(core, FIRST, 120_000, 600_000);
        let model = core.model().unwrap();
        assert!(!model.ctx.library.items.contains_key("other"));
    });
}
