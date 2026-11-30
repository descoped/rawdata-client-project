use std::fmt;
use std::str::FromStr;

/// A message id: a UUIDv7, 16 bytes big endian, laid out as PostgreSQL 18's `uuidv7()`. Ids order as unsigned bytes,
/// as the Java API's `RawdataIds.ORDER` does: `Ord` here is that order.
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct Id([u8; 16]);

impl Id {
    /// An id of its 16 bytes.
    #[must_use]
    pub fn from_bytes(bytes: [u8; 16]) -> Id {
        Id(bytes)
    }

    /// An id of a slice; `None` unless it is 16 bytes.
    pub fn from_slice(bytes: &[u8]) -> Option<Id> {
        <[u8; 16]>::try_from(bytes).ok().map(Id)
    }

    /// The id's 16 bytes.
    #[must_use]
    pub fn as_bytes(&self) -> &[u8; 16] {
        &self.0
    }

    /// The Unix time in milliseconds of a UUIDv7 id: its first 48 bits.
    #[must_use]
    pub fn timestamp_millis(&self) -> i64 {
        self.0[..6].iter().fold(0i64, |time, byte| time << 8 | i64::from(*byte))
    }

    /// The lowest UUIDv7 id of a millisecond: every id given at or after it orders at or after it. A UUIDv7 holds 48
    /// bits of time (until the year 10889); the bits above them are left out, and a time before 1970 is 1970.
    #[must_use]
    pub fn beginning_of(timestamp_millis: i64) -> Id {
        let mut bytes = [0u8; 16];
        bytes[..6].copy_from_slice(&timestamp_millis.max(0).to_be_bytes()[2..]);
        bytes[6] = 0x70; // version 7
        bytes[8] = 0x80; // variant
        Id(bytes)
    }
}

impl fmt::Display for Id {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        for (i, byte) in self.0.iter().enumerate() {
            if matches!(i, 4 | 6 | 8 | 10) {
                f.write_str("-")?;
            }
            write!(f, "{byte:02x}")?;
        }
        Ok(())
    }
}

impl fmt::Debug for Id {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Id({self})")
    }
}

impl FromStr for Id {
    type Err = crate::Error;

    /// Parses the hyphenated form, such as `0190f5a2-7c1e-7d3a-9f00-0123456789ab`: 32 hex digits, with hyphens
    /// at 8, 13, 18 and 23 and nowhere else.
    fn from_str(text: &str) -> crate::Result<Id> {
        let wrong = || crate::Error::new(crate::ErrorKind::InvalidArgument, format!("Not a UUID: {text}"));
        let given = text.as_bytes();
        if given.len() != 36 {
            return Err(wrong());
        }
        let mut digits = Vec::with_capacity(32);
        for (i, c) in given.iter().enumerate() {
            match (matches!(i, 8 | 13 | 18 | 23), *c) {
                (true, b'-') => {}
                (false, c) if c.is_ascii_hexdigit() => digits.push(c),
                _ => return Err(wrong()),
            }
        }
        let value = |c: u8| (c as char).to_digit(16).and_then(|d| u8::try_from(d).ok()).unwrap_or(0); // ASCII hex
        let mut bytes = [0u8; 16];
        let (pairs, _) = digits.as_chunks::<2>();
        for (byte, [high, low]) in bytes.iter_mut().zip(pairs) {
            *byte = value(*high) << 4 | value(*low);
        }
        Ok(Id(bytes))
    }
}

/// A message of a topic: an id (given by the provider if none is), an ordering group and sequence number, a
/// position, and its data as named binary contents.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Message {
    id: Option<Id>,
    ordering_group: Option<String>,
    sequence_number: i64,
    position: String,
    data: Vec<(String, Vec<u8>)>,
}

impl Message {
    /// A message at a position, without an id (the provider gives one) and without data.
    pub fn new(position: impl Into<String>) -> Message {
        Message {
            id: None,
            ordering_group: None,
            sequence_number: 0,
            position: position.into(),
            data: Vec::new(),
        }
    }

    /// The message with this id.
    #[must_use]
    pub fn with_id(mut self, id: Id) -> Message {
        self.id = Some(id);
        self
    }

    /// The message in this ordering group.
    #[must_use]
    pub fn with_ordering_group(mut self, group: impl Into<String>) -> Message {
        self.ordering_group = Some(group.into());
        self
    }

    /// The message with this sequence number in its ordering group.
    #[must_use]
    pub fn with_sequence_number(mut self, sequence_number: i64) -> Message {
        self.sequence_number = sequence_number;
        self
    }

    /// The message with a content under a key, replacing one of the same key.
    #[must_use]
    pub fn with_data(mut self, key: impl Into<String>, value: impl Into<Vec<u8>>) -> Message {
        let key = key.into();
        let value = value.into();
        match self.data.iter_mut().find(|(k, _)| *k == key) {
            Some(entry) => entry.1 = value,
            None => self.data.push((key, value)),
        }
        self
    }

    /// The id; `None` for a message to publish that the provider gives one.
    #[must_use]
    pub fn id(&self) -> Option<Id> {
        self.id
    }

    /// The ordering group, if any.
    #[must_use]
    pub fn ordering_group(&self) -> Option<&str> {
        self.ordering_group.as_deref()
    }

    /// The sequence number in the ordering group.
    #[must_use]
    pub fn sequence_number(&self) -> i64 {
        self.sequence_number
    }

    /// The position.
    #[must_use]
    pub fn position(&self) -> &str {
        &self.position
    }

    /// The content under a key.
    #[must_use]
    pub fn get(&self, key: &str) -> Option<&[u8]> {
        self.data
            .iter()
            .find(|(k, _)| k == key)
            .map(|(_, value)| value.as_slice())
    }

    /// The keys of the contents, in the order they were put.
    pub fn keys(&self) -> impl Iterator<Item = &str> {
        self.data.iter().map(|(key, _)| key.as_str())
    }

    /// The contents, in the order they were put.
    #[must_use]
    pub fn data(&self) -> &[(String, Vec<u8>)] {
        &self.data
    }

    pub(crate) fn to_pb(&self) -> crate::pb::Message {
        crate::pb::Message {
            id: self.id.map(|id| id.0.to_vec()).unwrap_or_default(),
            ordering_group: self.ordering_group.clone(),
            sequence_number: self.sequence_number,
            position: Some(self.position.clone()),
            data: self
                .data
                .iter()
                .map(|(key, value)| crate::pb::Entry {
                    key: key.clone(),
                    value: value.clone(),
                })
                .collect(),
        }
    }

    /// The message for the bridge, its contents moved, not copied.
    #[cfg(feature = "tokio")]
    pub(crate) fn into_pb(self) -> crate::pb::Message {
        crate::pb::Message {
            id: self.id.map(|id| id.0.to_vec()).unwrap_or_default(),
            ordering_group: self.ordering_group,
            sequence_number: self.sequence_number,
            position: Some(self.position),
            data: self
                .data
                .into_iter()
                .map(|(key, value)| crate::pb::Entry { key, value })
                .collect(),
        }
    }

    pub(crate) fn from_pb(message: crate::pb::Message) -> crate::Result<Message> {
        let id = if message.id.is_empty() {
            None
        } else {
            Some(
                Id::from_slice(&message.id)
                    .ok_or_else(|| crate::Error::protocol(format!("An id of {} bytes", message.id.len())))?,
            )
        };
        Ok(Message {
            id,
            ordering_group: message.ordering_group,
            sequence_number: message.sequence_number,
            position: message.position.unwrap_or_default(),
            data: message.data.into_iter().map(|entry| (entry.key, entry.value)).collect(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ids_print_parse_and_order_unsigned() {
        let id: Id = "0190f5a2-7c1e-7d3a-9f00-0123456789ab".parse().unwrap();
        assert_eq!(id.to_string(), "0190f5a2-7c1e-7d3a-9f00-0123456789ab");
        assert_eq!(id.timestamp_millis(), 0x0190_f5a2_7c1e);
        let high = Id::from_bytes([0xff; 16]);
        assert!(
            id < high,
            "unsigned: 0xff orders last, unlike Java's signed UUID.compareTo"
        );
        assert!("not-a-uuid".parse::<Id>().is_err());
        assert!("0190f5a27c1e7d3a9f000123456789ab0000".parse::<Id>().is_err());
        assert!(
            "0é90f5a27c1e7d3a9f000123456789a-b-c-d".parse::<Id>().is_err(),
            "no panic on a character of several bytes"
        );
        assert!("0190f5a2-7c1e-7d3a-9f00-0123456789+b".parse::<Id>().is_err(), "no sign");
        assert!(
            "0190f5a27-c1e-7d3a-9f00-0123456789ab".parse::<Id>().is_err(),
            "hyphens in their places"
        );
        assert_eq!(
            "0190F5A2-7C1E-7D3A-9F00-0123456789AB".parse::<Id>().unwrap(),
            id,
            "uppercase hex"
        );
        assert_eq!(Id::from_slice(&[1; 15]), None);
        let start = Id::beginning_of(1_700_000_000_000);
        assert_eq!(start.timestamp_millis(), 1_700_000_000_000);
        assert_eq!(start.as_bytes()[6] >> 4, 7);
    }

    #[test]
    fn messages_keep_their_contents_in_order() {
        let message = Message::new("p")
            .with_data("b", *b"2")
            .with_data("a", *b"1")
            .with_data("b", *b"3");
        assert_eq!(message.keys().collect::<Vec<_>>(), ["b", "a"]);
        assert_eq!(message.get("b"), Some(&b"3"[..]));
        assert_eq!(message.get("c"), None);
        let back = Message::from_pb(message.to_pb()).unwrap();
        assert_eq!(back, message);
    }
}
