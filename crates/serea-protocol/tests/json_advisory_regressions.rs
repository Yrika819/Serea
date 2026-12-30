//! Regressions for the three RustSec advisories against serde_json 1.0.151,
//! run against the vendored copy that the workspace patches in.

mod tests {
    use std::collections::HashMap;

    use serde::Deserialize;
    use serde_json::value::RawValue;
    use serde_json::{Map, Value, json};
    use serea_protocol::Trace;

    const RAW: &str = "$serde_json::private::RawValue";

    /// RUSTSEC-2026-0649: a RawValue taken from a Map must be one JSON value.
    #[test]
    fn rustsec_2026_0649_raw_value_from_map_is_validated() {
        for content in [r#"1,"role":"admin""#, "1\n2", "[1", "", " 1", "1 "] {
            let value = json!({ RAW: content });
            let map: Map<String, Value> = value.as_object().unwrap().clone();

            assert!(
                <&RawValue>::deserialize(&map).is_err(),
                "borrowed map: {content:?}"
            );
            assert!(
                <Box<RawValue>>::deserialize(&map).is_err(),
                "map ref: {content:?}"
            );
            assert!(
                <Box<RawValue>>::deserialize(map).is_err(),
                "owned map: {content:?}"
            );
            assert!(
                serde_json::from_value::<Box<RawValue>>(value.clone()).is_ok_and(|raw| {
                    // from_value re-serializes the object, so it stays literal.
                    serde_json::from_str::<Value>(raw.get()).unwrap() == value
                }),
                "from_value: {content:?}"
            );
        }

        let map: Map<String, Value> = json!({ RAW: "[1,2]" }).as_object().unwrap().clone();
        assert_eq!(<&RawValue>::deserialize(&map).unwrap().get(), "[1,2]");
    }

    /// Nests `layers` marker objects, each hiding 120 array levels in a string.
    fn nested_marker_payload(layers: usize) -> String {
        let mut nested = "1".to_string();
        for _ in 0..layers {
            let text = format!("{}{nested}{}", "[".repeat(120), "]".repeat(120))
                .replace('\\', "\\u005c")
                .replace('"', "\\u0022");
            nested = format!(r#"{{"{RAW}":"{text}"}}"#);
        }
        nested
    }

    /// RUSTSEC-2026-0650: marker keys must not restart the recursion budget.
    /// Serea keeps them literal, so the payload stays one object with a string.
    #[test]
    fn rustsec_2026_0650_nested_marker_keys_stay_literal() {
        let payload = nested_marker_payload(400);
        let assert_literal = |value: &Value| {
            let object = value.as_object().expect("object");
            assert_eq!(object.len(), 1);
            assert!(object[RAW].is_string());
        };

        let parsed: Value = serde_json::from_str(&payload).unwrap();
        assert_literal(&parsed);
        assert_literal(&serde_json::from_slice(payload.as_bytes()).unwrap());
        assert_literal(&serde_json::from_reader(payload.as_bytes()).unwrap());
        assert_literal(&Value::deserialize(&parsed).unwrap());

        let raw: Box<RawValue> = serde_json::from_str(&payload).unwrap();
        assert_eq!(raw.get(), payload);
        assert_literal(&Value::deserialize(&*raw).unwrap());

        let trace: Trace = serde_json::from_str(&format!(r#"{{"future":{payload}}}"#)).unwrap();
        assert_literal(&serde_json::to_value(trace).unwrap()["future"]);
    }

    /// RUSTSEC-2026-0659: a bad boolean map key must report a valid UTF-8 message.
    #[test]
    fn rustsec_2026_0659_bool_map_key_error_is_utf8() {
        for key in ["éx", "☃", "yes"] {
            let text = format!(r#"{{"{key}":1}}"#);
            for error in [
                serde_json::from_str::<HashMap<bool, i32>>(&text).unwrap_err(),
                serde_json::from_slice::<HashMap<bool, i32>>(text.as_bytes()).unwrap_err(),
                serde_json::from_reader::<_, HashMap<bool, i32>>(text.as_bytes()).unwrap_err(),
            ] {
                let message = error.to_string();
                assert!(std::str::from_utf8(message.as_bytes()).is_ok(), "{key}");
                assert!(message.contains(key), "{key}: {message:?}");
            }
        }
    }
}
