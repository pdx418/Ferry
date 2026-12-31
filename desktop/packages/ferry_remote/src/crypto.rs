use super::Result;
use base64::{engine::general_purpose::URL_SAFE_NO_PAD as B64, Engine};
use hkdf::Hkdf;
use rand::{rngs::OsRng, RngCore};
use ring::{aead, agreement, rand::SystemRandom};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use zeroize::ZeroizeOnDrop;

pub const MAX_CONTROL: usize = 128 * 1024;
pub fn random<const N: usize>() -> [u8; N] {
    let mut b = [0; N];
    OsRng.fill_bytes(&mut b);
    b
}
pub fn b64(b: impl AsRef<[u8]>) -> String {
    B64.encode(b)
}
pub fn unb64(s: &str) -> Result<Vec<u8>> {
    B64.decode(s).map_err(|_| "无效的编码".into())
}
pub fn id() -> String {
    b64(random::<16>())
}
pub fn raw_id(s: &str) -> Result<[u8; 16]> {
    if s.len() != 22 {
        return Err("标识无效".into());
    }
    unb64(s)?.try_into().map_err(|_| "标识无效".into())
}
pub fn sha(data: impl AsRef<[u8]>) -> [u8; 32] {
    Sha256::digest(data).into()
}

/// Deliberately no Debug/Display. Serialize only inside the authenticated local vault.
#[derive(Clone, Serialize, Deserialize, ZeroizeOnDrop)]
pub struct Key(pub [u8; 32]);
impl Key {
    pub fn new() -> Self {
        Self(random())
    }
    pub fn parse(s: &str) -> Result<Self> {
        if s.len() != 43 {
            return Err("密钥无效".into());
        }
        Ok(Self(unb64(s)?.try_into().map_err(|_| "密钥无效")?))
    }
    pub fn encoded(&self) -> String {
        b64(self.0)
    }
    pub fn hash(&self) -> String {
        b64(sha(self.0))
    }
    pub fn derive(&self, salt: &[u8], info: &[u8]) -> Self {
        let mut k = Self([0; 32]);
        Hkdf::<Sha256>::new(Some(salt), &self.0)
            .expand(info, &mut k.0)
            .expect("32-byte HKDF output");
        k
    }
    pub fn guest_auth(&self, id: &str) -> Result<Self> {
        Ok(self.derive(&raw_id(id)?, b"ferry.auth.v1"))
    }
    pub fn seal(&self, aad: &[u8], data: &[u8]) -> Result<Vec<u8>> {
        let key = aead::LessSafeKey::new(
            aead::UnboundKey::new(&aead::AES_256_GCM, &self.0).map_err(|_| "密钥不可用")?,
        );
        let iv = random::<12>();
        let mut body = data.to_vec();
        key.seal_in_place_append_tag(
            aead::Nonce::assume_unique_for_key(iv),
            aead::Aad::from(aad),
            &mut body,
        )
        .map_err(|_| "数据加密失败")?;
        let mut result = Vec::with_capacity(12 + body.len());
        result.extend_from_slice(&iv);
        result.extend_from_slice(&body);
        Ok(result)
    }
    pub fn open(&self, aad: &[u8], data: &[u8]) -> Result<Vec<u8>> {
        if data.len() < 28 {
            return Err("密文不完整".into());
        }
        let key = aead::LessSafeKey::new(
            aead::UnboundKey::new(&aead::AES_256_GCM, &self.0).map_err(|_| "密钥不可用")?,
        );
        let iv = data[..12].try_into().map_err(|_| "加密参数无效")?;
        let mut body = data[12..].to_vec();
        let plain = key
            .open_in_place(
                aead::Nonce::assume_unique_for_key(iv),
                aead::Aad::from(aad),
                &mut body,
            )
            .map_err(|_| "内容或设备身份校验失败")?;
        let len = plain.len();
        body.truncate(len);
        Ok(body)
    }
}
pub fn aad(from: &str, to: &str, channel: char) -> String {
    format!("ferry.v1|{from}|{to}|{channel}")
}

/// Pairing private keys are single-use and never enter a saved invitation.
pub struct Ephemeral(agreement::EphemeralPrivateKey);
impl Ephemeral {
    pub fn generate() -> Result<(Self, String)> {
        let sk = agreement::EphemeralPrivateKey::generate(&agreement::X25519, &SystemRandom::new())
            .map_err(|_| "无法创建配对密钥")?;
        let pk = sk.compute_public_key().map_err(|_| "无法获取配对公钥")?;
        Ok((Self(sk), b64(pk.as_ref())))
    }
    pub fn agree(self, peer: &str, transcript: &[u8]) -> Result<Key> {
        let pk = agreement::UnparsedPublicKey::new(&agreement::X25519, unb64(peer)?);
        agreement::agree_ephemeral(self.0, &pk, |secret| {
            let mut key = Key([0; 32]);
            Hkdf::<Sha256>::new(Some(&sha(transcript)), secret)
                .expand(b"ferry.pair.v1", &mut key.0)
                .expect("valid key length");
            key
        })
        .map_err(|_| "配对身份验证失败".to_owned())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn sealed_identity_and_auth() {
        let k = Key::new();
        let id = id();
        let a = k.guest_auth(&id).unwrap();
        assert_ne!(k.hash(), a.hash());
        let c = k.seal(b"a", b"private bytes").unwrap();
        assert_eq!(k.open(b"a", &c).unwrap(), b"private bytes");
        assert!(k.open(b"b", &c).is_err());
        assert!(a.open(b"a", &c).is_err());
        assert_ne!(k.seal(b"a", b"private bytes").unwrap(), c);
    }
    #[test]
    fn pair_both_sides_derive_same_key() {
        let (a, ap) = Ephemeral::generate().unwrap();
        let (b, bp) = Ephemeral::generate().unwrap();
        assert_eq!(
            a.agree(&bp, b"ferry").unwrap().hash(),
            b.agree(&ap, b"ferry").unwrap().hash()
        );
    }
}
