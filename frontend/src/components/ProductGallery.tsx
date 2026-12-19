'use client';
import { useState } from 'react';
import type { Product } from '@/lib/types';
import { img } from '@/components/UI';
import styles from './ProductGallery.module.css';

export default function ProductGallery({ product }: { product: Product }) {
  const [selected, setSelected] = useState<string | null>(null);
  const images = (product.images || []).filter(item => item && typeof item.imageUrl === 'string' && item.imageUrl.trim());
  const primary = images.find(item => item.isPrimary);
  const ordered = primary ? [primary, ...images.filter(item => item !== primary)] : images;
  const urls = [...new Set(ordered.map(item => item.imageUrl.trim()))];
  const fallback = '/placeholder.svg';
  const active = selected && urls.includes(selected) ? selected : (urls[0] || img(product) || fallback);

  return <div className={styles.gallery}>
    <div className="galleryMain">
      <img key={active} src={active} alt={product.name}
        onError={event => {
          const image = event.currentTarget;
          if (image.getAttribute('src') !== fallback) image.src = fallback;
        }} />
    </div>
    {urls.length > 1 && <div className={styles.thumbnails} aria-label="Ảnh sản phẩm">
      {urls.map((url, index) => <button key={url} type="button"
        className={`${styles.thumbnail} ${active === url ? styles.selected : ''}`}
        aria-label={`Xem ảnh ${index + 1} của ${product.name}`}
        aria-pressed={active === url} onClick={() => setSelected(url)}>
        <img src={url} alt="" onError={event => {
          const image = event.currentTarget;
          if (image.getAttribute('src') !== fallback) image.src = fallback;
        }} />
      </button>)}
    </div>}
  </div>;
}
