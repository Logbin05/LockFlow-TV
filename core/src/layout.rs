//! Раскладка главного экрана: Избранное (верхний ряд), сетка и скрытые.
//! Конфиг хранит только списки id, а актуальная раскладка каждый раз
//! собирается из установленных приложений — удалённые просто исчезают,
//! новые встают в конец сетки.

use crate::config::Config;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{HashMap, HashSet};

pub const SETTINGS_ID: &str = "launcher:settings";

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
#[serde(default)]
pub struct App {
    pub id: String,
    pub label: String,
    pub pkg: String,
    pub system: bool,
    pub version: String,
    pub color: String,
    pub icon: String,
}

#[derive(Serialize, Debug)]
pub struct Layout {
    pub dock: Vec<App>,
    pub grid: Vec<App>,
    pub hidden: Vec<App>,
    pub columns: u32,
}

pub fn builtin_apps() -> Vec<App> {
    vec![App {
        id: SETTINGS_ID.into(),
        label: "Настройки ТВ".into(),
        system: true,
        color: "#45546E".into(),
        ..App::default()
    }]
}

fn take<'a>(
    by_id: &HashMap<&str, &'a App>,
    ids: &[String],
    limit: usize,
    used: &mut HashSet<&'a str>,
) -> Vec<App> {
    let mut out = Vec::new();
    for id in ids {
        if out.len() >= limit {
            break;
        }
        if let Some(app) = by_id.get(id.as_str()) {
            if used.insert(app.id.as_str()) {
                out.push((*app).clone());
            }
        }
    }
    out
}

pub fn arrange(apps: &[App], cfg: &Config) -> Layout {
    let by_id: HashMap<&str, &App> = apps.iter().map(|a| (a.id.as_str(), a)).collect();
    let mut used: HashSet<&str> = HashSet::new();

    let hidden_ids: Vec<String> = cfg.hidden.iter().filter(|id| *id != SETTINGS_ID).cloned().collect();
    let hidden = take(&by_id, &hidden_ids, usize::MAX, &mut used);
    let dock = take(&by_id, &cfg.favorites, cfg.columns as usize, &mut used);
    let mut grid = take(&by_id, &cfg.order, usize::MAX, &mut used);

    let mut rest: Vec<&App> = apps.iter().filter(|a| !used.contains(a.id.as_str())).collect();
    rest.sort_by_key(|a| a.label.to_lowercase());
    grid.extend(rest.into_iter().cloned());

    Layout { dock, grid, hidden, columns: cfg.columns }
}

fn ids(apps: &[App]) -> Vec<String> {
    apps.iter().map(|a| a.id.clone()).collect()
}

fn str_list(v: &Value) -> Result<Vec<String>, String> {
    let arr = v.as_array().ok_or("Ожидался список")?;
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for item in arr {
        let s = item.as_str().ok_or("Ожидался список строк")?;
        if seen.insert(s) {
            out.push(s.to_string());
        }
    }
    Ok(out)
}

pub fn apply_op(cfg: &mut Config, apps: &[App], op: &Value) -> Result<(), String> {
    let kind = op["op"].as_str().ok_or("Не указана операция")?;
    let id = op["id"].as_str().unwrap_or_default().to_string();
    let value = op["value"].as_bool().unwrap_or(true);
    let current = arrange(apps, cfg);
    let need_id = || {
        if apps.iter().any(|a| a.id == id) {
            Ok(())
        } else {
            Err("Приложение не найдено".to_string())
        }
    };

    match kind {
        "favorite" => {
            need_id()?;
            let mut favorites = ids(&current.dock);
            favorites.retain(|x| *x != id);
            let mut order = ids(&current.grid);
            order.retain(|x| *x != id);
            if value {
                if favorites.len() >= cfg.columns as usize {
                    return Err(format!(
                        "В Избранном помещается {} приложений — сначала уберите одно",
                        cfg.columns
                    ));
                }
                favorites.push(id.clone());
                cfg.hidden.retain(|x| *x != id);
            } else {
                order.insert(0, id.clone());
            }
            cfg.favorites = favorites;
            cfg.order = order;
        }
        "hide" => {
            need_id()?;
            if id == SETTINGS_ID {
                return Err("Этот значок нельзя скрыть".into());
            }
            cfg.hidden.retain(|x| *x != id);
            if value {
                cfg.hidden.push(id.clone());
                cfg.favorites.retain(|x| *x != id);
                cfg.order.retain(|x| *x != id);
            } else {
                cfg.order = ids(&current.grid);
                cfg.order.push(id);
            }
        }
        "move" => {
            need_id()?;
            let index = op["index"].as_u64().ok_or("Не указана позиция")? as usize;
            let in_dock = current.dock.iter().any(|a| a.id == id);
            let mut list = if in_dock { ids(&current.dock) } else { ids(&current.grid) };
            let from = list.iter().position(|x| *x == id).ok_or("Скрытое приложение нельзя двигать")?;
            let item = list.remove(from);
            list.insert(index.min(list.len()), item);
            if in_dock {
                cfg.favorites = list;
            } else {
                cfg.order = list;
            }
        }
        "set" => {
            if let Some(v) = op.get("favorites") {
                let f = str_list(v)?;
                if f.len() > cfg.columns as usize {
                    return Err(format!("В Избранном помещается {} приложений", cfg.columns));
                }
                cfg.favorites = f;
            }
            if let Some(v) = op.get("order") {
                cfg.order = str_list(v)?;
            }
            if let Some(v) = op.get("hidden") {
                cfg.hidden = str_list(v)?;
                cfg.hidden.retain(|x| x != SETTINGS_ID);
            }
        }
        "reset" => cfg.order.clear(),
        _ => return Err(format!("Неизвестная операция: {kind}")),
    }
    Ok(())
}

/// При первом запуске кладём в Избранное популярные приложения, если они есть.
/// Возвращает true, если конфиг изменился.
pub fn seed_favorites(cfg: &mut Config, apps: &[App]) -> bool {
    if cfg.favorites_seeded || apps.len() <= builtin_apps().len() {
        return false;
    }
    const PREFERRED: &[&str] = &[
        "com.google.android.youtube.tv",
        "com.liskovsoft.smarttubetv.beta",
        "com.liskovsoft.smarttubetv",
        "com.google.android.youtube",
        "ru.kinopoisk.tv",
        "ru.kinopoisk",
        "ru.ivi.client",
        "ru.more.play",
        "com.android.chrome",
        "com.android.browser",
        "org.xbmc.kodi",
        "com.mxtech.videoplayer.ad",
        "com.android.vending",
    ];
    let limit = cfg.columns.saturating_sub(1) as usize;
    let mut favorites = Vec::new();
    for pkg in PREFERRED {
        if favorites.len() >= limit {
            break;
        }
        if let Some(app) = apps.iter().find(|a| a.pkg == *pkg) {
            if !favorites.contains(&app.id) {
                favorites.push(app.id.clone());
            }
        }
    }
    favorites.push(SETTINGS_ID.into());
    cfg.favorites = favorites;
    cfg.favorites_seeded = true;
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn app(id: &str, label: &str) -> App {
        App { id: id.into(), label: label.into(), pkg: id.split('/').next().unwrap().into(), ..App::default() }
    }

    fn sample() -> Vec<App> {
        let mut v = vec![app("b/B", "Браузер"), app("y/Y", "YouTube"), app("a/A", "Аудио"), app("k/K", "Кино")];
        v.extend(builtin_apps());
        v
    }

    fn grid_ids(cfg: &Config, apps: &[App]) -> Vec<String> {
        ids(&arrange(apps, cfg).grid)
    }

    #[test]
    fn new_apps_sorted_by_label() {
        let cfg = Config::default();
        let l = arrange(&sample(), &cfg);
        let labels: Vec<_> = l.grid.iter().map(|a| a.label.as_str()).collect();
        assert_eq!(labels, ["YouTube", "Аудио", "Браузер", "Кино", "Настройки ТВ"]);
    }

    #[test]
    fn favorite_hide_move() {
        let apps = sample();
        let mut cfg = Config::default();
        apply_op(&mut cfg, &apps, &json!({"op": "favorite", "id": "k/K"})).unwrap();
        assert_eq!(ids(&arrange(&apps, &cfg).dock), ["k/K"]);

        apply_op(&mut cfg, &apps, &json!({"op": "hide", "id": "b/B"})).unwrap();
        assert!(!grid_ids(&cfg, &apps).contains(&"b/B".to_string()));
        assert_eq!(ids(&arrange(&apps, &cfg).hidden), ["b/B"]);

        apply_op(&mut cfg, &apps, &json!({"op": "move", "id": "launcher:settings", "index": 0})).unwrap();
        assert_eq!(grid_ids(&cfg, &apps)[0], "launcher:settings");

        assert!(apply_op(&mut cfg, &apps, &json!({"op": "hide", "id": SETTINGS_ID})).is_err());

        apply_op(&mut cfg, &apps, &json!({"op": "favorite", "id": "k/K", "value": false})).unwrap();
        assert!(arrange(&apps, &cfg).dock.is_empty());
        assert_eq!(grid_ids(&cfg, &apps)[0], "k/K");
    }

    #[test]
    fn dock_is_limited_by_columns() {
        let apps = sample();
        let mut cfg = Config { columns: 4, ..Config::default() };
        for id in ["a/A", "b/B", "k/K", "y/Y"] {
            apply_op(&mut cfg, &apps, &json!({"op": "favorite", "id": id})).unwrap();
        }
        assert!(apply_op(&mut cfg, &apps, &json!({"op": "favorite", "id": SETTINGS_ID})).is_err());
    }

    #[test]
    fn uninstalled_apps_disappear() {
        let mut cfg = Config::default();
        cfg.favorites = vec!["gone/G".into(), "y/Y".into()];
        let l = arrange(&sample(), &cfg);
        assert_eq!(ids(&l.dock), ["y/Y"]);
    }

    #[test]
    fn seeds_once() {
        let mut apps = sample();
        apps.push(App { id: "com.google.android.youtube.tv/M".into(), pkg: "com.google.android.youtube.tv".into(), ..App::default() });
        let mut cfg = Config::default();
        assert!(seed_favorites(&mut cfg, &apps));
        assert_eq!(cfg.favorites, ["com.google.android.youtube.tv/M", SETTINGS_ID]);
        assert!(!seed_favorites(&mut cfg, &apps));
    }
}
